package org.sipdroid.sipua

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * App-side owner of the Rust engine. It is the single [SipCallbacks]
 * implementation, keeps the foreground service and audio engine in sync with
 * the call state, and exposes a small listener API for the UI.
 *
 * Callbacks arrive on Rust worker threads; listeners that touch views must
 * post to the main looper themselves.
 */
object SipCallController : SipCallbacks {

    interface Listener {
        fun onRegistrationState(registered: Boolean, reason: String)

        fun onCallState(state: Int, remoteUri: String, displayName: String, detail: String)

        fun onMediaActive(active: Boolean, sampleRate: Int)

        fun onRecordingState(recording: Boolean) {}

        fun onCallHistoryUpdated() {}

        fun onAudioRouteChanged() {}
    }

    const val STATE_IDLE = 0
    const val STATE_INCOMING = 1
    const val STATE_DIALING = 2
    const val STATE_RINGING = 3
    const val STATE_ACTIVE = 4
    const val STATE_HOLD = 5

    private const val PREFS = "sipdroid_native"
    private const val KEY_STATUS = "status_notification"
    private const val KEY_STUN = "stun_enabled"
    private const val KEY_AUTO_RECORD = "auto_record"
    private const val KEY_CODEC = "codec_pref"
    private const val KEY_AUDIO_EFFECTS = "audio_effects"
    private const val KEY_ACCOUNTS = "accounts_json"
    private const val KEY_ACTIVE_ID = "active_account_id"
    private const val KEY_USER = "username"
    private const val KEY_PASSWORD = "password"
    private const val KEY_SERVER = "server"
    private const val KEY_PORT = "port"
    private const val KEY_TRANSPORT = "transport"
    private const val KEY_PROTOCOL = "protocol"
    private const val CONFIGURE_DEDUP_MS = 2_000L

    private val listeners = CopyOnWriteArrayList<Listener>()
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "sip-config") }
    private val reconnectExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "sip-reconnect")
    }

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var audio: SipAudioEngine? = null

    @Volatile
    private var initialized = false

    @Volatile
    private var configured = false

    @Volatile
    private var registered = false

    @Volatile
    private var registrationReason = ""

    @Volatile
    private var callState = STATE_IDLE

    @Volatile
    private var mediaActive = false

    @Volatile
    private var remoteUri = ""

    @Volatile
    private var displayName = ""

    @Volatile
    private var lastDetail = ""

    @Volatile
    private var speakerOn = false

    @Volatile
    private var muted = false

    @Volatile
    private var sessionNumber = ""

    @Volatile
    private var sessionDisplayName = ""

    @Volatile
    private var pendingOutgoingName = ""

    @Volatile
    private var sessionDirection = SipCallStatsDb.DIR_OUTGOING

    @Volatile
    private var sessionStartedAt = 0L

    @Volatile
    private var sessionConnectedAt = 0L

    @Volatile
    private var sessionConnectedElapsed = 0L

    @Volatile
    private var sessionRecordingPath: String? = null

    /** True while the call is held automatically because audio focus was lost. */
    @Volatile
    private var autoHeldByFocus = false

    /** True after the user explicitly unregistered; suppresses auto-reconnect. */
    @Volatile
    private var registrationStopped = false

    @Volatile
    private var tcpReconnectAttempt = 0

    @Volatile
    private var tcpReconnectPending = false

    @Volatile
    private var networkRetryPending = false

    @Volatile
    private var networkRetryAttempt = 0

    /** 0 stopped, 1 status, 2 incoming call, 3 active/ringing call. */
    @Volatile
    private var lastServiceMode = 0

    @Volatile
    private var lastServiceCaller = ""

    @Volatile
    private var lastConfigureSignature: String? = null

    @Volatile
    private var lastConfigureAt = 0L

    fun initialize(context: Context) {
        synchronized(this) {
            if (initialized) return
            val application = context.applicationContext
            appContext = application
            audio = SipAudioEngine(application).also { engine ->
                engine.setAudioEffectsEnabled(audioEffectsEnabled(application))
                engine.setOnRouteChangedListener {
                    speakerOn = engine.isSpeakerOn()
                    for (listener in listeners) {
                        listener.onAudioRouteChanged()
                    }
                }
                engine.setOnAudioFocusLostListener { onAudioFocusLost() }
            }
            SipNative.init(this)
            SipNative.setCodecPreference(codecPreference(application))
            initialized = true
        }
    }

    fun configure(
        context: Context,
        username: String,
        password: String,
        server: String,
        port: Int,
        transport: String,
    ) {
        initialize(context)
        val application = appContext ?: return
        val normalized = normalizeAccountInput(
            id = activeAccountId(application) ?: "",
            label = "",
            username = username,
            password = password,
            server = server,
            port = port,
            transport = transport,
        )
        Log.i(
            "SipCallController",
            "configure user=${normalized.username} server=${normalized.server} " +
                "port=${normalized.port} transport=${normalized.transport}",
        )
        // Settings and switches can fire configure twice within a second;
        // re-registering the same account would orphan the previous binding.
        val signature = buildString {
            append(normalized.username).append('\u0000')
            append(normalized.password.hashCode()).append('\u0000')
            append(normalized.server).append('\u0000')
            append(normalized.port).append('\u0000')
            append(normalized.transport).append('\u0000')
            append(stunEnabled(application))
        }
        synchronized(this) {
            val now = SystemClock.elapsedRealtime()
            if (signature == lastConfigureSignature &&
                now - lastConfigureAt < CONFIGURE_DEDUP_MS
            ) {
                Log.i("SipCallController", "configure skipped: duplicate within 2s")
                return
            }
            lastConfigureSignature = signature
            lastConfigureAt = now
        }
        saveConfig(
            application,
            normalized.username,
            normalized.password,
            normalized.server,
            normalized.port,
            normalized.transport,
        )
        configured = true
        registered = false
        registrationReason = "Connecting..."
        registrationStopped = false
        tcpReconnectPending = false
        for (listener in listeners) {
            listener.onRegistrationState(false, "Connecting...")
        }
        updateService()
        executor.execute {
            SipNative.setCodecPreference(codecPreference(application))
            SipNative.configureAndRegister(
                normalized.username,
                normalized.password,
                normalized.server,
                normalized.port,
                normalized.transport,
                stunEnabled(application),
            )
            SipNetworkMonitor.start(application)
        }
    }

    /** Re-registers from the saved account. Returns false when none is saved. */
    fun register(context: Context): Boolean {
        val config = loadAccount(context) ?: return false
        tcpReconnectAttempt = 0
        configure(
            context,
            config.username,
            config.password,
            config.server,
            config.port,
            config.transport,
        )
        return true
    }

    fun unregister() {
        SipNative.unregister()
        SipNetworkMonitor.stop()
        registrationStopped = true
        tcpReconnectPending = false
        tcpReconnectAttempt = 0
        networkRetryPending = false
        networkRetryAttempt = 0
        registered = false
        registrationReason = ""
        for (listener in listeners) {
            listener.onRegistrationState(false, "")
        }
        updateService()
    }

    fun placeCall(target: String, contactName: String = ""): Boolean {
        if (!configured) return false
        pendingOutgoingName = contactName.trim()
        val ok = SipNative.placeCall(target)
        if (!ok) {
            pendingOutgoingName = ""
        }
        return ok
    }

    fun answer() {
        Log.i("SipCallController", "answer()")
        val context = appContext
        if (context != null &&
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(
                "SipCallController",
                "answering without RECORD_AUDIO: outbound call audio will be silent",
            )
            mainHandler.post {
                Toast.makeText(
                    context,
                    "Microphone permission is missing; the other side will not hear you",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
        // Any local ringback/tone must stop the instant we answer.
        audio?.stopRingback()
        SipNative.answerCall()
    }

    fun hangup() {
        Log.i("SipCallController", "hangup()")
        SipNative.hangupCall()
    }

    fun setMuted(muted: Boolean) {
        this.muted = muted
        audio?.setMuted(muted)
    }

    fun isMuted(): Boolean = muted

    fun connectedElapsedRealtime(): Long = sessionConnectedElapsed

    fun setHeld(held: Boolean) {
        autoHeldByFocus = false
        SipNative.setHeld(held)
    }

    fun sendDtmf(digit: Char) {
        SipNative.sendDtmf(digit)
    }

    fun playDtmfFeedback(digit: Char) {
        audio?.playDtmfFeedback(digit)
    }

    fun activeAudioRouteLabel(): String = audio?.activeRouteLabel() ?: "Earpiece"

    /** 0 unknown/idle, 1 good, 2 fair, 3 poor. */
    fun callQuality(): Int = if (initialized) SipNative.getCallQuality() else 0

    fun setSpeaker(on: Boolean) {
        speakerOn = on
        audio?.setSpeaker(on)
    }

    fun isSpeakerOn(): Boolean = audio?.isSpeakerOn() ?: speakerOn

    fun setBluetooth(on: Boolean) {
        if (on) speakerOn = false
        audio?.setBluetooth(on)
    }

    fun isBluetoothOn(): Boolean = audio?.isBluetoothOn() ?: false

    fun hasBluetooth(): Boolean = audio?.hasBluetoothHeadset() ?: false

    fun onNetworkChanged() {
        SipNative.onNetworkChanged()
    }

    /**
     * Reports that the device has no usable network. The native core keeps its
     * sockets; a later [onNetworkChanged] rebinds and re-registers once
     * connectivity returns.
     */
    fun onNetworkLost() {
        if (!configured) return
        networkRetryAttempt = 0
        if (registered || registrationReason != "No network") {
            registered = false
            registrationReason = "No network"
            for (listener in listeners) {
                listener.onRegistrationState(false, "No network")
            }
        }
        updateService()
    }

    @Synchronized
    fun refreshCallService() {
        if (callState != STATE_IDLE) {
            // Force one re-dispatch even when the mode/caller are unchanged.
            lastServiceMode = 0
            updateService()
        }
    }

    fun isRegistered(): Boolean = registered

    fun isConfigured(): Boolean = configured

    fun registrationReason(): String = registrationReason

    fun currentCallState(): Int = callState

    fun currentRemoteUri(): String = remoteUri

    fun currentDisplayName(): String = displayName

    fun currentDetail(): String = lastDetail

    fun isMediaActive(): Boolean = mediaActive

    fun addListener(listener: Listener) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun statusNotificationsEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_STATUS, true)

    /** Opt-in STUN NAT discovery; off by default to preserve server NAT traversal. */
    fun stunEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_STUN, false)

    fun setStunEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_STUN, enabled)
            .apply()
    }

    fun setStatusNotificationsEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_STATUS, enabled)
            .apply()
        updateService()
    }

    fun autoRecordEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_RECORD, false)

    fun setAutoRecordEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_RECORD, enabled)
            .apply()
    }

    fun codecPreference(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_CODEC, "auto")
            .orEmpty()
            .ifBlank { "auto" }

    fun setCodecPreference(context: Context, preference: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CODEC, preference)
            .apply()
        if (initialized) {
            SipNative.setCodecPreference(preference)
        }
    }

    fun codecPreferenceLabel(preference: String): String = when (preference) {
        "pcmu_first" -> "US / Japan first"
        "pcma_only" -> "International only"
        "pcmu_only" -> "US / Japan only"
        else -> "Automatic"
    }

    fun audioEffectsEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUDIO_EFFECTS, true)

    fun setAudioEffectsEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUDIO_EFFECTS, enabled)
            .apply()
        audio?.setAudioEffectsEnabled(enabled)
    }

    fun isRecording(): Boolean = audio?.isRecording() ?: false

    fun setRecording(on: Boolean): Boolean {
        val engine = audio ?: return false
        return if (on) {
            val number = sessionNumber.ifBlank { SipCallStatsDb.cleanSipNumber(remoteUri) }
            val path = engine.startRecording(number)
            val active = path != null
            if (active) {
                sessionRecordingPath = path
            }
            notifyRecordingState(active)
            active
        } else {
            val stopped = engine.stopRecording()
            if (stopped != null) {
                sessionRecordingPath = stopped
            }
            notifyRecordingState(false)
            true
        }
    }

    private fun notifyRecordingState(recording: Boolean) {
        for (listener in listeners) {
            listener.onRecordingState(recording)
        }
    }

    override fun onRegistrationState(isRegistered: Boolean, reason: String) {
        Log.i("SipCallController", "onRegistrationState registered=$isRegistered reason=$reason")
        if (!isRegistered && isNetworkFailure(reason)) {
            // configure() never reached the registrar; let the next attempt
            // through even when it lands inside the duplicate window.
            lastConfigureAt = 0L
        }
        registered = isRegistered
        registrationReason = reason
        if (isRegistered) {
            tcpReconnectAttempt = 0
            networkRetryAttempt = 0
        } else {
            if (!registrationStopped &&
                (reason.contains("unreachable", ignoreCase = true) ||
                    reason.contains("probe connect", ignoreCase = true))
            ) {
                scheduleNetworkRetry()
            }
            if (reason == "Connection closed" || reason == "Connection lost") {
                // The TCP signaling socket is gone; rebuild the core with backoff.
                scheduleTcpReconnect()
            }
        }
        for (listener in listeners) {
            listener.onRegistrationState(isRegistered, reason)
        }
        updateService()
    }

    /** True when a failed registration was caused by the network, not by bad config. */
    private fun isNetworkFailure(reason: String): Boolean {
        val text = reason.lowercase()
        if (text == "connecting..." || text == "registering") return false
        return text.contains("unreachable") ||
            text.contains("network") ||
            text.contains("timeout") ||
            text.contains("timed out") ||
            text.contains("connection closed") ||
            text.contains("connection lost") ||
            text.contains("lookup") ||
            text.contains("tcp connect")
    }

    /**
     * Android often reports `onAvailable` a moment before the route is usable,
     * so a probe can fail with "Network is unreachable". Retry with backoff
     * instead of leaving the account offline until a manual reconnect.
     */
    private fun scheduleNetworkRetry() {
        if (registrationStopped || networkRetryPending || networkRetryAttempt >= 5) return
        val delayMs = when (networkRetryAttempt) {
            0 -> 2_000L
            1 -> 5_000L
            2 -> 10_000L
            else -> 20_000L
        }
        networkRetryPending = true
        networkRetryAttempt++
        reconnectExecutor.schedule({
            networkRetryPending = false
            if (registrationStopped || registered) return@schedule
            val context = appContext ?: return@schedule
            if (!SipNetworkMonitor.hasValidatedInternet()) {
                scheduleNetworkRetry()
                return@schedule
            }
            Log.i(
                "SipCallController",
                "network retry: connectivity restored (attempt $networkRetryAttempt)",
            )
            if (configured) {
                onNetworkChanged()
            } else {
                val saved = loadAccount(context) ?: return@schedule
                configure(
                    context,
                    saved.username,
                    saved.password,
                    saved.server,
                    saved.port,
                    saved.transport,
                )
            }
        }, delayMs, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    /** Rebuilds a TCP account after its signaling socket drops, with backoff. */
    private fun scheduleTcpReconnect() {
        if (registrationStopped || tcpReconnectPending) return
        val context = appContext ?: return
        val account = loadAccount(context) ?: return
        if (!account.transport.equals("tcp", ignoreCase = true)) return
        tcpReconnectPending = true
        val delayMs = when (tcpReconnectAttempt) {
            0 -> 5_000L
            1 -> 10_000L
            2 -> 20_000L
            3 -> 30_000L
            else -> 60_000L
        }
        tcpReconnectAttempt++
        reconnectExecutor.schedule({
            tcpReconnectPending = false
            if (registrationStopped || registered) return@schedule
            val ctx = appContext ?: return@schedule
            val saved = loadAccount(ctx) ?: return@schedule
            configure(
                ctx,
                saved.username,
                saved.password,
                saved.server,
                saved.port,
                saved.transport,
            )
        }, delayMs, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    /** Cellular/WhatsApp audio focus grab: hold the SIP call cleanly. */
    private fun onAudioFocusLost() {
        if (callState != STATE_ACTIVE) return
        autoHeldByFocus = true
        SipNative.setHeld(true)
        val context = appContext ?: return
        mainHandler.post {
            android.widget.Toast.makeText(
                context,
                "Call placed on hold",
                android.widget.Toast.LENGTH_SHORT,
            ).show()
        }
    }

    override fun onCallState(state: Int, uri: String, name: String, detail: String) {
        val previousState = callState
        Log.i("SipCallController", "onCallState $previousState -> $state detail=$detail")
        callState = state
        remoteUri = uri
        lastDetail = detail
        // Local ringback only while an outgoing call rings before any media.
        if (state == STATE_RINGING && !mediaActive) {
            audio?.startRingback()
        } else {
            audio?.stopRingback()
        }
        var effectiveName = name.trim()
        if (state != STATE_IDLE) {
            val cleaned = SipCallStatsDb.cleanSipNumber(uri)
            val rawName = name.trim()
            val cleanedIncomingName = if (rawName.startsWith("sip:", ignoreCase = true) ||
                rawName.startsWith("sips:", ignoreCase = true)
            ) {
                SipCallStatsDb.cleanSipNumber(rawName)
            } else {
                rawName
            }
            val sameNumber = sessionNumber.equals(cleaned, ignoreCase = true)
            val candidateName = when {
                cleanedIncomingName.isNotBlank() &&
                    !cleanedIncomingName.equals(cleaned, ignoreCase = true) -> cleanedIncomingName
                pendingOutgoingName.isNotBlank() -> pendingOutgoingName
                sameNumber &&
                    sessionDisplayName.isNotBlank() &&
                    !sessionDisplayName.equals(cleaned, ignoreCase = true) -> sessionDisplayName
                appContext != null && cleaned.isNotBlank() ->
                    SipCallStatsDb.resolveContactName(appContext!!, cleaned)
                else -> ""
            }
            effectiveName = candidateName
            displayName = candidateName
            if (previousState == STATE_IDLE || sessionStartedAt == 0L) {
                sessionStartedAt = System.currentTimeMillis()
                sessionConnectedAt = 0L
                sessionConnectedElapsed = 0L
                sessionRecordingPath = null
                sessionDirection = if (state == STATE_INCOMING) {
                    SipCallStatsDb.DIR_INCOMING
                } else {
                    SipCallStatsDb.DIR_OUTGOING
                }
                sessionNumber = cleaned
                sessionDisplayName = candidateName
            } else {
                if (sessionNumber.isBlank() && cleaned.isNotBlank()) {
                    sessionNumber = cleaned
                }
                if (candidateName.isNotBlank()) {
                    sessionDisplayName = candidateName
                }
            }
            if (state == STATE_ACTIVE) {
                if (sessionConnectedAt == 0L) {
                    sessionConnectedAt = System.currentTimeMillis()
                    sessionConnectedElapsed = SystemClock.elapsedRealtime()
                }
                val ctx = appContext
                if (ctx != null && autoRecordEnabled(ctx) && !isRecording()) {
                    setRecording(true)
                }
            }
        } else {
            val endedAt = System.currentTimeMillis()
            audio?.stop()
            val stoppedPath = audio?.stopRecording()
            val finalRecordingPath = stoppedPath ?: sessionRecordingPath
            notifyRecordingState(false)
            muted = false
            speakerOn = false
            audio?.release()

            val recordedNumber = sessionNumber.ifBlank { SipCallStatsDb.cleanSipNumber(uri) }
            val recordedName = sessionDisplayName.ifBlank {
                effectiveName.ifBlank { displayName }
            }
            val startedAt = if (sessionStartedAt > 0L) sessionStartedAt else endedAt
            var durationSec = if (sessionConnectedAt > 0L) {
                ((endedAt - sessionConnectedAt) / 1000L).coerceAtLeast(1L)
            } else {
                0L
            }
            if (durationSec == 0L && !finalRecordingPath.isNullOrBlank()) {
                val wav = File(finalRecordingPath)
                if (wav.exists() && wav.length() > 44L) {
                    durationSec = ((wav.length() - 44L) / 16000L).coerceAtLeast(1L)
                }
            }
            val finalDirection = if (sessionDirection == SipCallStatsDb.DIR_INCOMING && sessionConnectedAt == 0L) {
                SipCallStatsDb.DIR_MISSED
            } else {
                sessionDirection
            }

            displayName = ""
            pendingOutgoingName = ""
            sessionNumber = ""
            sessionDisplayName = ""
            sessionDirection = SipCallStatsDb.DIR_OUTGOING
            sessionStartedAt = 0L
            sessionConnectedAt = 0L
            sessionConnectedElapsed = 0L
            sessionRecordingPath = null

            val ctx = appContext
            if (ctx != null && recordedNumber.isNotBlank()) {
                executor.execute {
                    val resolvedName = if (recordedName.isBlank() || recordedName == recordedNumber) {
                        SipCallStatsDb.resolveContactName(ctx, recordedNumber)
                    } else {
                        recordedName
                    }
                    SipCallStatsDb.get(ctx).insertCall(
                        number = recordedNumber,
                        displayName = resolvedName,
                        direction = finalDirection,
                        startedAt = startedAt,
                        durationSec = durationSec,
                        recordingPath = finalRecordingPath,
                    )
                    if (finalDirection == SipCallStatsDb.DIR_MISSED) {
                        SipCallService.notifyMissedCall(ctx, resolvedName, recordedNumber)
                    }
                    for (listener in listeners) {
                        listener.onCallHistoryUpdated()
                    }
                }
            }
        }
        for (listener in listeners) {
            listener.onCallState(state, uri, effectiveName, detail)
        }
        updateService()
    }

    override fun onMediaActive(active: Boolean, sampleRate: Int) {
        mediaActive = active
        if (active) {
            // Any real audio (early media or answer) replaces local ringback.
            audio?.stopRingback()
            audio?.start()
        } else {
            audio?.stop()
        }
        for (listener in listeners) {
            listener.onMediaActive(active, sampleRate)
        }
        if (active) {
            updateService()
        }
    }

    /** Resets the cached service state after Android destroys the service. */
    @Synchronized
    internal fun onServiceDestroyed() {
        lastServiceMode = 0
        lastServiceCaller = ""
    }

    @Synchronized
    private fun updateService() {
        val context = appContext ?: return
        val caller = displayName.ifBlank { SipCallStatsDb.cleanSipNumber(remoteUri) }
        val mode = when {
            callState == STATE_INCOMING -> 2
            callState != STATE_IDLE -> 3
            registered && statusNotificationsEnabled(context) -> 1
            else -> 0
        }
        val targetCaller = if (mode == 2 || mode == 3) caller else ""
        // REGISTER refreshes and media callbacks fire often; restarting the
        // same notification resets the call chronometer, so skip no-ops.
        if (mode == lastServiceMode && targetCaller == lastServiceCaller) return
        try {
            when (mode) {
                3 -> SipCallService.startCall(context, targetCaller, incoming = false)
                2 -> SipCallService.startCall(context, targetCaller, incoming = true)
                1 -> {
                    Log.i("SipCallController", "starting background service for incoming calls")
                    SipCallService.startStatus(context)
                }
                else -> {
                    if (registered) {
                        Log.i(
                            "SipCallController",
                            "background service skipped: status notifications disabled",
                        )
                    }
                    SipCallService.stop(context)
                }
            }
            lastServiceMode = mode
            lastServiceCaller = targetCaller
        } catch (error: Exception) {
            Log.w("SipCallController", "foreground service update failed: ${error.message}")
        }
    }

    private fun saveConfig(
        context: Context,
        username: String,
        password: String,
        server: String,
        port: Int,
        transport: String,
    ) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_USER, username)
            .putString(KEY_PASSWORD, password)
            .putString(KEY_SERVER, server)
            .putInt(KEY_PORT, port)
            .putString(KEY_TRANSPORT, transport)
            .apply()
    }

    fun loadAccount(context: Context): SavedAccount? {
        val accounts = listAccounts(context)
        if (accounts.isEmpty()) return null
        val activeId = activeAccountId(context)
        return accounts.firstOrNull { it.id == activeId } ?: accounts.first()
    }

    fun activeAccountId(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ACTIVE_ID, null)

    fun listAccounts(context: Context): List<SavedAccount> {
        val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = preferences.getString(KEY_ACCOUNTS, null)
        if (!raw.isNullOrBlank()) {
            return parseAccounts(raw)
        }
        val migrated = loadSingleConfig(context) ?: migrateLegacyAccount(context) ?: return emptyList()
        val withId = migrated.copy(id = "acc_1")
        writeAccounts(context, listOf(withId), withId.id)
        return listOf(withId)
    }

    fun saveAccount(
        context: Context,
        id: String?,
        label: String,
        username: String,
        password: String,
        server: String,
        port: Int,
        transport: String,
        activate: Boolean = true,
    ): SavedAccount {
        val existing = listAccounts(context).toMutableList()
        val finalId = id?.takeIf { it.isNotBlank() } ?: "acc_${UUID.randomUUID().toString().take(8)}"
        val normalized = normalizeAccountInput(
            id = finalId,
            label = label,
            username = username,
            password = password,
            server = server,
            port = port,
            transport = transport,
        )
        val idx = existing.indexOfFirst { it.id == finalId }
        if (idx >= 0) {
            existing[idx] = normalized
        } else {
            existing.add(normalized)
        }
        val activeId = if (activate) normalized.id else (activeAccountId(context) ?: normalized.id)
        writeAccounts(context, existing, activeId)
        if (activate || activeId == normalized.id) {
            configure(
                context,
                normalized.username,
                normalized.password,
                normalized.server,
                normalized.port,
                normalized.transport,
            )
        }
        return normalized
    }

    fun selectAccount(context: Context, accountId: String): Boolean {
        val accounts = listAccounts(context)
        val chosen = accounts.firstOrNull { it.id == accountId } ?: return false
        writeAccounts(context, accounts, chosen.id)
        configure(
            context,
            chosen.username,
            chosen.password,
            chosen.server,
            chosen.port,
            chosen.transport,
        )
        return true
    }

    fun deleteAccount(context: Context, accountId: String) {
        val accounts = listAccounts(context).filterNot { it.id == accountId }
        val wasActive = activeAccountId(context) == accountId
        if (accounts.isEmpty()) {
            writeAccounts(context, emptyList(), null)
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_USER)
                .remove(KEY_PASSWORD)
                .remove(KEY_SERVER)
                .remove(KEY_PORT)
                .remove(KEY_TRANSPORT)
                .apply()
            configured = false
            unregister()
            return
        }
        val nextActive = if (wasActive) accounts.first() else {
            accounts.firstOrNull { it.id == activeAccountId(context) } ?: accounts.first()
        }
        writeAccounts(context, accounts, nextActive.id)
        if (wasActive) {
            configure(
                context,
                nextActive.username,
                nextActive.password,
                nextActive.server,
                nextActive.port,
                nextActive.transport,
            )
        }
    }

    private fun normalizeAccountInput(
        id: String,
        label: String,
        username: String,
        password: String,
        server: String,
        port: Int,
        transport: String,
    ): SavedAccount {
        var cleanUser = username.trim()
        var cleanServer = server.trim()
            .removePrefix("sip:")
            .removePrefix("sips:")
            .removePrefix("SIP:")
            .removePrefix("SIPS:")
            .substringBefore(';')
            .substringBefore('?')
            .substringBefore('/')
            .trim()
        var cleanPort = if (port in 1..65535) port else 5060

        if (cleanUser.contains('@') && cleanServer.isEmpty()) {
            cleanServer = cleanUser.substringAfter('@').trim()
            cleanUser = cleanUser.substringBefore('@').trim()
        }
        if (cleanServer.count { it == ':' } == 1 && !cleanServer.startsWith('[')) {
            val hostPart = cleanServer.substringBefore(':').trim()
            val portPart = cleanServer.substringAfter(':').trim().toIntOrNull()
            if (hostPart.isNotEmpty() && portPart != null && portPart in 1..65535) {
                cleanServer = hostPart
                if (port == 5060 || port <= 0) {
                    cleanPort = portPart
                }
            }
        }
        return SavedAccount(
            id = id,
            label = label.trim(),
            username = cleanUser,
            password = password,
            server = cleanServer,
            port = cleanPort,
            transport = if (transport.equals("tcp", ignoreCase = true)) "tcp" else "udp",
        )
    }

    private fun writeAccounts(context: Context, accounts: List<SavedAccount>, activeId: String?) {
        val array = JSONArray()
        for (acc in accounts) {
            array.put(
                JSONObject().apply {
                    put("id", acc.id)
                    put("label", acc.label)
                    put("username", acc.username)
                    put("password", acc.password)
                    put("server", acc.server)
                    put("port", acc.port)
                    put("transport", acc.transport)
                },
            )
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ACCOUNTS, array.toString())
            .putString(KEY_ACTIVE_ID, activeId)
            .apply()
    }

    private fun parseAccounts(raw: String): List<SavedAccount> {
        val result = ArrayList<SavedAccount>()
        try {
            val array = JSONArray(raw)
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val username = obj.optString("username").trim()
                val server = obj.optString("server").trim()
                if (username.isEmpty() || server.isEmpty()) continue
                result.add(
                    SavedAccount(
                        id = obj.optString("id").ifBlank { "acc_${i + 1}" },
                        label = obj.optString("label"),
                        username = username,
                        password = obj.optString("password"),
                        server = server,
                        port = obj.optInt("port", 5060).takeIf { it in 1..65535 } ?: 5060,
                        transport = obj.optString("transport", "udp"),
                    ),
                )
            }
        } catch (error: Exception) {
            Log.w("SipCallController", "failed to parse saved accounts: ${error.message}")
        }
        return result
    }

    private fun loadSingleConfig(context: Context): SavedAccount? {
        val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val username = preferences.getString(KEY_USER, null)
        val server = preferences.getString(KEY_SERVER, null)
        if (!username.isNullOrBlank() && !server.isNullOrBlank()) {
            return SavedAccount(
                id = "acc_1",
                label = "",
                username = username,
                password = preferences.getString(KEY_PASSWORD, "").orEmpty(),
                server = server,
                port = preferences.getInt(KEY_PORT, 5060),
                transport = preferences.getString(KEY_TRANSPORT, "udp").orEmpty(),
            )
        }
        return null
    }

    /**
     * One-time import of the legacy Sipdroid account, which lived in the
     * default shared preferences (`<package>_preferences`) under the keys
     * `username`, `password`, `server`, `port` (String) and `protocol`.
     */
    private fun migrateLegacyAccount(context: Context): SavedAccount? {
        val legacy = context.getSharedPreferences(
            "${context.packageName}_preferences",
            Context.MODE_PRIVATE,
        )
        val username = legacy.getString(KEY_USER, null)?.takeIf { it.isNotBlank() } ?: return null
        val server = legacy.getString(KEY_SERVER, null)?.takeIf { it.isNotBlank() } ?: return null
        val port = legacy.getString(KEY_PORT, null)?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 5060
        val transport = legacy.getString(KEY_PROTOCOL, null)
            ?.lowercase()
            // The Rust core speaks UDP/TCP only; legacy TLS accounts fall back
            // to TCP on the same port.
            ?.let { if (it == "tls") "tcp" else it }
            ?.takeIf { it == "tcp" || it == "udp" }
            ?: "udp"
        val account = SavedAccount(
            id = "acc_1",
            label = "",
            username = username,
            password = legacy.getString(KEY_PASSWORD, "").orEmpty(),
            server = server,
            port = port,
            transport = transport,
        )
        saveConfig(
            context,
            account.username,
            account.password,
            account.server,
            account.port,
            account.transport,
        )
        return account
    }

    fun exportBackupJson(context: Context): String {
        val accounts = listAccounts(context)
        val activeId = activeAccountId(context)
        val accountsArray = JSONArray()
        for (acc in accounts) {
            accountsArray.put(
                JSONObject().apply {
                    put("id", acc.id)
                    put("label", acc.label)
                    put("username", acc.username)
                    put("password", acc.password)
                    put("server", acc.server)
                    put("port", acc.port)
                    put("transport", acc.transport)
                },
            )
        }
        val settingsObj = JSONObject().apply {
            put("codecPreference", codecPreference(context))
            put("audioEffectsEnabled", audioEffectsEnabled(context))
            put("autoRecordEnabled", autoRecordEnabled(context))
            put("statusNotificationsEnabled", statusNotificationsEnabled(context))
            put("stunEnabled", stunEnabled(context))
            put("autoUpdateEnabled", SipAppUpdater.autoDownloadEnabled(context))
            put("balanceDisplayEnabled", AmarIpBalanceClient.isEnabled(context))
        }
        return JSONObject().apply {
            put("version", 1)
            put("exportedAt", System.currentTimeMillis())
            if (activeId != null) put("activeAccountId", activeId)
            put("accounts", accountsArray)
            put("settings", settingsObj)
        }.toString(2)
    }

    fun importBackupJson(context: Context, rawJson: String): ImportResult {
        val root = try {
            JSONObject(rawJson)
        } catch (error: Exception) {
            throw IllegalArgumentException("Invalid JSON backup file")
        }
        val accountsArray = root.optJSONArray("accounts")
        val settingsObj = root.optJSONObject("settings")
        if (accountsArray == null && settingsObj == null) {
            throw IllegalArgumentException("Backup file contains no accounts or settings")
        }

        if (settingsObj != null) {
            if (settingsObj.has("codecPreference")) {
                setCodecPreference(context, settingsObj.optString("codecPreference", "auto"))
            }
            if (settingsObj.has("audioEffectsEnabled")) {
                setAudioEffectsEnabled(context, settingsObj.optBoolean("audioEffectsEnabled", true))
            }
            if (settingsObj.has("autoRecordEnabled")) {
                setAutoRecordEnabled(context, settingsObj.optBoolean("autoRecordEnabled", false))
            }
            if (settingsObj.has("statusNotificationsEnabled")) {
                setStatusNotificationsEnabled(
                    context,
                    settingsObj.optBoolean("statusNotificationsEnabled", true),
                )
            }
            if (settingsObj.has("stunEnabled")) {
                setStunEnabled(context, settingsObj.optBoolean("stunEnabled", false))
            }
            if (settingsObj.has("autoUpdateEnabled")) {
                SipAppUpdater.setAutoDownloadEnabled(
                    context,
                    settingsObj.optBoolean("autoUpdateEnabled", true),
                )
            }
            if (settingsObj.has("balanceDisplayEnabled")) {
                AmarIpBalanceClient.setEnabled(
                    context,
                    settingsObj.optBoolean("balanceDisplayEnabled", false),
                )
            }
        }

        val merged = listAccounts(context).toMutableList()
        var importedCount = 0
        var firstImportedId: String? = null
        if (accountsArray != null) {
            for (i in 0 until accountsArray.length()) {
                val obj = accountsArray.optJSONObject(i) ?: continue
                val rawUser = obj.optString("username").trim()
                val rawServer = obj.optString("server").trim()
                if (rawUser.isEmpty() || (rawServer.isEmpty() && !rawUser.contains('@'))) continue
                val candidateId = obj.optString("id").ifBlank {
                    "acc_${UUID.randomUUID().toString().take(8)}"
                }
                val normalized = normalizeAccountInput(
                    id = candidateId,
                    label = obj.optString("label"),
                    username = rawUser,
                    password = obj.optString("password"),
                    server = rawServer,
                    port = obj.optInt("port", 5060),
                    transport = obj.optString("transport", "udp"),
                )
                val existingIndex = merged.indexOfFirst {
                    it.id == normalized.id ||
                        (it.username == normalized.username &&
                            it.server.equals(normalized.server, ignoreCase = true) &&
                            it.port == normalized.port)
                }
                val saved = if (existingIndex >= 0) {
                    val kept = normalized.copy(id = merged[existingIndex].id)
                    merged[existingIndex] = kept
                    kept
                } else {
                    merged.add(normalized)
                    normalized
                }
                if (firstImportedId == null) firstImportedId = saved.id
                importedCount++
            }
        }

        var activated = false
        if (merged.isNotEmpty()) {
            val requestedActive = root.optString("activeAccountId").takeIf { id ->
                merged.any { it.id == id }
            }
            val nextActive = requestedActive ?: firstImportedId ?: activeAccountId(context) ?: merged.first().id
            writeAccounts(context, merged, nextActive)
            activated = register(context)
        }
        return ImportResult(importedAccounts = importedCount, activated = activated)
    }

    data class ImportResult(
        val importedAccounts: Int,
        val activated: Boolean,
    )

    data class SavedAccount(
        val id: String = "",
        val label: String = "",
        val username: String,
        val password: String,
        val server: String,
        val port: Int,
        val transport: String,
    )
}
