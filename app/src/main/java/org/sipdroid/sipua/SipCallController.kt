package org.sipdroid.sipua

import android.content.Context
import android.util.Log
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
    }

    const val STATE_IDLE = 0
    const val STATE_INCOMING = 1
    const val STATE_DIALING = 2
    const val STATE_RINGING = 3
    const val STATE_ACTIVE = 4
    const val STATE_HOLD = 5

    private const val PREFS = "sipdroid_native"
    private const val KEY_STATUS = "status_notification"
    private const val KEY_AUTO_RECORD = "auto_record"
    private const val KEY_USER = "username"
    private const val KEY_PASSWORD = "password"
    private const val KEY_SERVER = "server"
    private const val KEY_PORT = "port"
    private const val KEY_TRANSPORT = "transport"
    private const val KEY_PROTOCOL = "protocol"

    private val listeners = CopyOnWriteArrayList<Listener>()
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "sip-config") }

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
    private var sessionNumber = ""

    @Volatile
    private var sessionDisplayName = ""

    @Volatile
    private var sessionDirection = SipCallStatsDb.DIR_OUTGOING

    @Volatile
    private var sessionStartedAt = 0L

    @Volatile
    private var sessionConnectedAt = 0L

    @Volatile
    private var sessionRecordingPath: String? = null

    fun initialize(context: Context) {
        synchronized(this) {
            if (initialized) return
            val application = context.applicationContext
            appContext = application
            audio = SipAudioEngine(application)
            SipNative.init(this)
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
        saveConfig(application, username, password, server, port, transport)
        configured = true
        executor.execute {
            SipNative.configureAndRegister(username, password, server, port, transport)
            SipNetworkMonitor.start(application)
        }
    }

    /** Re-registers from the saved account. Returns false when none is saved. */
    fun register(context: Context): Boolean {
        val config = loadConfig(context) ?: return false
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
        registered = false
        updateService()
    }

    fun placeCall(target: String): Boolean = configured && SipNative.placeCall(target)

    fun answer() {
        SipNative.answerCall()
    }

    fun hangup() {
        SipNative.hangupCall()
    }

    fun setMuted(muted: Boolean) {
        audio?.setMuted(muted)
    }

    fun setHeld(held: Boolean) {
        SipNative.setHeld(held)
    }

    fun sendDtmf(digit: Char) {
        SipNative.sendDtmf(digit)
    }

    fun setSpeaker(on: Boolean) {
        speakerOn = on
        if (on) audio?.setBluetooth(false)
        audio?.setSpeaker(on)
    }

    fun isSpeakerOn(): Boolean = speakerOn

    fun setBluetooth(on: Boolean) {
        if (on) speakerOn = false
        audio?.setSpeaker(speakerOn)
        audio?.setBluetooth(on)
    }

    fun isBluetoothOn(): Boolean = audio?.isBluetoothOn() ?: false

    fun hasBluetooth(): Boolean = audio?.hasBluetoothHeadset() ?: false

    fun onNetworkChanged() {
        SipNative.onNetworkChanged()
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
        registered = isRegistered
        registrationReason = reason
        for (listener in listeners) {
            listener.onRegistrationState(isRegistered, reason)
        }
        updateService()
    }

    override fun onCallState(state: Int, uri: String, name: String, detail: String) {
        val previousState = callState
        callState = state
        remoteUri = uri
        displayName = name
        lastDetail = detail
        if (state != STATE_IDLE) {
            val cleaned = SipCallStatsDb.cleanSipNumber(uri)
            if (previousState == STATE_IDLE || sessionStartedAt == 0L) {
                sessionStartedAt = System.currentTimeMillis()
                sessionConnectedAt = 0L
                sessionRecordingPath = null
                sessionDirection = if (state == STATE_INCOMING) {
                    SipCallStatsDb.DIR_INCOMING
                } else {
                    SipCallStatsDb.DIR_OUTGOING
                }
                sessionNumber = cleaned
                sessionDisplayName = name.trim()
            } else {
                if (sessionNumber.isBlank() && cleaned.isNotBlank()) {
                    sessionNumber = cleaned
                }
                if (sessionDisplayName.isBlank() && name.isNotBlank()) {
                    sessionDisplayName = name.trim()
                }
            }
            if (state == STATE_ACTIVE) {
                if (sessionConnectedAt == 0L) {
                    sessionConnectedAt = System.currentTimeMillis()
                }
                val ctx = appContext
                if (ctx != null && autoRecordEnabled(ctx) && !isRecording()) {
                    setRecording(true)
                }
            }
        } else {
            val endedAt = System.currentTimeMillis()
            val stoppedPath = audio?.stopRecording()
            val finalRecordingPath = stoppedPath ?: sessionRecordingPath
            notifyRecordingState(false)
            speakerOn = false
            audio?.release()

            val recordedNumber = sessionNumber.ifBlank { SipCallStatsDb.cleanSipNumber(uri) }
            val recordedName = sessionDisplayName.ifBlank { name.trim() }
            val startedAt = if (sessionStartedAt > 0L) sessionStartedAt else endedAt
            val durationSec = if (sessionConnectedAt > 0L) {
                ((endedAt - sessionConnectedAt) / 1000L).coerceAtLeast(1L)
            } else {
                0L
            }
            val finalDirection = if (sessionDirection == SipCallStatsDb.DIR_INCOMING && sessionConnectedAt == 0L) {
                SipCallStatsDb.DIR_MISSED
            } else {
                sessionDirection
            }

            sessionNumber = ""
            sessionDisplayName = ""
            sessionDirection = SipCallStatsDb.DIR_OUTGOING
            sessionStartedAt = 0L
            sessionConnectedAt = 0L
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
                }
            }
        }
        for (listener in listeners) {
            listener.onCallState(state, uri, name, detail)
        }
        updateService()
    }

    override fun onMediaActive(active: Boolean, sampleRate: Int) {
        mediaActive = active
        if (active) {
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

    private fun updateService() {
        val context = appContext ?: return
        try {
            when {
                callState != STATE_IDLE -> SipCallService.startCall(
                    context,
                    displayName.ifEmpty { remoteUri },
                    callState == STATE_INCOMING,
                )
                registered && statusNotificationsEnabled(context) ->
                    SipCallService.startStatus(context)
                else -> SipCallService.stop(context)
            }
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

    fun loadAccount(context: Context): SavedAccount? = loadConfig(context)

    private fun loadConfig(context: Context): SavedAccount? {
        val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val username = preferences.getString(KEY_USER, null)
        val server = preferences.getString(KEY_SERVER, null)
        if (!username.isNullOrBlank() && !server.isNullOrBlank()) {
            return SavedAccount(
                username = username,
                password = preferences.getString(KEY_PASSWORD, "").orEmpty(),
                server = server,
                port = preferences.getInt(KEY_PORT, 5060),
                transport = preferences.getString(KEY_TRANSPORT, "udp").orEmpty(),
            )
        }
        return migrateLegacyAccount(context)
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

    data class SavedAccount(
        val username: String,
        val password: String,
        val server: String,
        val port: Int,
        val transport: String,
    )
}
