package org.sipdroid.sipua

import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.widget.Chronometer
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * PenguinOS Liquid Glass in-call screen. Caller information and controls are
 * driven entirely by [SipCallController] callbacks.
 */
class SipInCallActivity : android.app.Activity(), SipCallController.Listener {

    private lateinit var incomingControls: View
    private lateinit var activeControls: View
    private lateinit var dtmfOverlay: View
    private lateinit var dtmfDigits: EditText
    private lateinit var bluetoothContainer: View
    private lateinit var avatarBackground: FrameLayout
    private lateinit var avatarText: TextView
    private lateinit var callerName: TextView
    private lateinit var callerNumber: TextView
    private lateinit var callerState: TextView
    private lateinit var chronometer: Chronometer
    private lateinit var recordingIndicator: View
    private lateinit var recordButton: ImageButton
    private lateinit var routeBadge: TextView
    private lateinit var qualityBadge: View
    private lateinit var qualityBadgeText: TextView
    private lateinit var qualityBars: SignalBarsView

    private val qualityHandler = Handler(Looper.getMainLooper())
    private val qualityPoll = object : Runnable {
        override fun run() {
            updateQualityBadge()
            qualityHandler.postDelayed(this, 1_500L)
        }
    }

    private var muted = false
    private var held = false
    private var bluetooth = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Show the incoming call over the lock screen and wake the display.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
            )
        }
        setContentView(R.layout.activity_sip_incall)
        bindViews()
        SipCallController.initialize(this)
        wireControls()
        render(
            SipCallController.currentCallState(),
            SipCallController.currentRemoteUri(),
            SipCallController.currentDisplayName(),
            SipCallController.currentDetail(),
        )
    }

    private fun bindViews() {
        incomingControls = findViewById(R.id.incall_incoming_controls)
        activeControls = findViewById(R.id.incall_controls)
        dtmfOverlay = findViewById(R.id.dtmf_overlay)
        dtmfDigits = findViewById(R.id.digits)
        bluetoothContainer = findViewById(R.id.ctrl_bluetooth_container)
        avatarBackground = findViewById(R.id.caller_avatar)
        avatarText = findViewById(R.id.caller_avatar_text)
        callerName = findViewById(R.id.caller_name)
        callerNumber = findViewById(R.id.caller_number)
        callerState = findViewById(R.id.caller_state)
        chronometer = findViewById(R.id.call_chronometer)
        recordingIndicator = findViewById(R.id.recording_indicator)
        recordButton = findViewById(R.id.ctrl_record)
        routeBadge = findViewById(R.id.route_badge)
        qualityBadge = findViewById(R.id.quality_badge)
        qualityBadgeText = findViewById(R.id.quality_badge_text)
        qualityBars = findViewById(R.id.quality_bars)
        dtmfDigits.isFocusable = false
    }

    private fun wireControls() {
        findViewById<ImageButton>(R.id.ctrl_answer).setOnClickListener {
            SipCallController.answer()
        }
        findViewById<ImageButton>(R.id.ctrl_decline).setOnClickListener {
            SipCallController.hangup()
        }
        findViewById<ImageButton>(R.id.ctrl_end).setOnClickListener {
            SipCallController.hangup()
        }
        findViewById<ImageButton>(R.id.ctrl_mute).setOnClickListener {
            muted = !muted
            SipCallController.setMuted(muted)
            setToggle(findViewById(R.id.ctrl_mute), muted)
        }
        findViewById<ImageButton>(R.id.ctrl_speaker).setOnClickListener {
            val on = !SipCallController.isSpeakerOn()
            SipCallController.setSpeaker(on)
            setToggle(findViewById(R.id.ctrl_speaker), on)
            if (on) {
                bluetooth = false
                setToggle(findViewById(R.id.ctrl_bluetooth), false)
            }
        }
        findViewById<ImageButton>(R.id.ctrl_hold).setOnClickListener {
            held = !held
            SipCallController.setHeld(held)
            setToggle(findViewById(R.id.ctrl_hold), held)
        }
        recordButton.setOnClickListener {
            val next = !SipCallController.isRecording()
            val ok = SipCallController.setRecording(next)
            if (next && !ok) {
                Toast.makeText(this, "Recording unavailable", Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<ImageButton>(R.id.ctrl_bluetooth).setOnClickListener {
            bluetooth = !bluetooth
            SipCallController.setBluetooth(bluetooth)
            setToggle(findViewById(R.id.ctrl_bluetooth), bluetooth)
            setToggle(findViewById(R.id.ctrl_speaker), SipCallController.isSpeakerOn())
        }
        findViewById<ImageButton>(R.id.ctrl_dialpad).setOnClickListener {
            dtmfOverlay.visibility = View.VISIBLE
        }
        findViewById<ImageButton>(R.id.dtmf_close).setOnClickListener {
            dtmfOverlay.visibility = View.GONE
        }
        wireDtmfKeys()
    }

    private fun wireDtmfKeys() {
        val digits = mapOf(
            R.id.one to "1", R.id.two to "2", R.id.three to "3",
            R.id.four to "4", R.id.five to "5", R.id.six to "6",
            R.id.seven to "7", R.id.eight to "8", R.id.nine to "9",
            R.id.star to "*", R.id.zero to "0", R.id.pound to "#",
        )
        for ((id, digit) in digits) {
            findViewById<View>(id).setOnClickListener {
                SipCallController.sendDtmf(digit[0])
                SipCallController.playDtmfFeedback(digit[0])
                dtmfDigits.text.append(digit)
            }
        }
    }

    private fun render(state: Int, uri: String, name: String, detail: String) {
        if (state == SipCallController.STATE_IDLE) {
            finish()
            return
        }
        val number = SipCallStatsDb.cleanSipNumber(uri)
        val rawName = name.trim()
        val cleanName = if (rawName.startsWith("sip:", ignoreCase = true) ||
            rawName.startsWith("sips:", ignoreCase = true)
        ) {
            SipCallStatsDb.cleanSipNumber(rawName)
        } else {
            rawName
        }
        val label = cleanName.ifBlank { number }
        callerName.text = label
        val showNumber = cleanName.isNotBlank() &&
            number.isNotBlank() &&
            !cleanName.equals(number, ignoreCase = true)
        callerNumber.text = if (showNumber) number else ""
        callerNumber.visibility = if (showNumber) View.VISIBLE else View.GONE
        avatarText.text = SipRecents.initial(label)
        (avatarBackground.background as? android.graphics.drawable.GradientDrawable)?.let {
            it.setColor(SipRecents.avatarColor(label))
        }
        val incoming = state == SipCallController.STATE_INCOMING
        incomingControls.visibility = if (incoming) View.VISIBLE else View.GONE
        activeControls.visibility = if (incoming) View.GONE else View.VISIBLE
        when (state) {
            SipCallController.STATE_INCOMING -> {
                callerState.text = "Incoming call"
                callerState.setTextColor(getColor(R.color.accent_blue))
                stopChronometer()
            }
            SipCallController.STATE_DIALING -> {
                callerState.text = detail.ifBlank { "Calling" }
                callerState.setTextColor(getColor(R.color.text_secondary))
                stopChronometer()
            }
            SipCallController.STATE_RINGING -> {
                callerState.text = detail.ifBlank { "Ringing" }
                callerState.setTextColor(getColor(R.color.text_secondary))
                stopChronometer()
            }
            SipCallController.STATE_HOLD -> {
                callerState.text = "On hold"
                callerState.setTextColor(getColor(R.color.incall_textOnHold))
                stopChronometer()
            }
            else -> {
                callerState.text = "Connected"
                callerState.setTextColor(getColor(R.color.incall_textConnected))
                startChronometer()
            }
        }
        // Keep the screen awake while ringing; during a call let the proximity
        // sensor blank it as usual.
        if (state == SipCallController.STATE_INCOMING) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        held = state == SipCallController.STATE_HOLD
        setToggle(findViewById(R.id.ctrl_hold), held)
        updateRecordingUi(SipCallController.isRecording())
        updateRouteBadge()
    }

    private fun updateRouteBadge() {
        val label = SipCallController.activeAudioRouteLabel()
        routeBadge.text = label
        routeBadge.visibility = if (label.isBlank()) View.GONE else View.VISIBLE
    }

    private fun updateQualityBadge() {
        val state = SipCallController.currentCallState()
        val visible = state != SipCallController.STATE_IDLE &&
            state != SipCallController.STATE_INCOMING &&
            SipCallController.isMediaActive()
        if (!visible) {
            qualityBadge.visibility = View.GONE
            return
        }
        val level = SipCallController.callQuality()
        qualityBars.setLevel(level)
        qualityBadgeText.text = when (level) {
            4 -> "Excellent"
            3 -> "Good"
            2 -> "Fair"
            1 -> "Poor"
            else -> "Connecting"
        }
        qualityBadgeText.setTextColor(
            when (level) {
                4, 3 -> getColor(R.color.accent_call)
                2 -> getColor(R.color.quality_amber)
                1 -> getColor(R.color.danger)
                else -> getColor(R.color.text_secondary)
            },
        )
        qualityBadge.visibility = View.VISIBLE
    }

    private fun updateRecordingUi(recording: Boolean) {
        recordButton.isSelected = recording
        val tint = if (recording) getColor(R.color.danger) else getColor(R.color.text_primary)
        recordButton.imageTintList = ColorStateList.valueOf(tint)
        recordingIndicator.visibility = if (recording) View.VISIBLE else View.GONE
    }

    private fun startChronometer() {
        val base = SipCallController.connectedElapsedRealtime()
            .takeIf { it > 0L } ?: SystemClock.elapsedRealtime()
        chronometer.base = base
        if (chronometer.visibility != View.VISIBLE) {
            chronometer.start()
            chronometer.visibility = View.VISIBLE
        }
    }

    private fun stopChronometer() {
        chronometer.stop()
        chronometer.visibility = View.GONE
    }

    private fun setToggle(button: View, active: Boolean) {
        button.isSelected = active
        val tint = if (active) Color.BLACK else getColor(R.color.text_primary)
        (button as? ImageButton)?.imageTintList = ColorStateList.valueOf(tint)
    }

    override fun onStart() {
        super.onStart()
        SipCallController.addListener(this)
        bluetoothContainer.visibility = if (SipCallController.hasBluetooth()) View.VISIBLE else View.GONE
        muted = SipCallController.isMuted()
        bluetooth = SipCallController.isBluetoothOn()
        setToggle(findViewById(R.id.ctrl_mute), muted)
        setToggle(findViewById(R.id.ctrl_speaker), SipCallController.isSpeakerOn())
        setToggle(findViewById(R.id.ctrl_bluetooth), bluetooth)
        updateRecordingUi(SipCallController.isRecording())
        render(
            SipCallController.currentCallState(),
            SipCallController.currentRemoteUri(),
            SipCallController.currentDisplayName(),
            SipCallController.currentDetail(),
        )
        updateQualityBadge()
        qualityHandler.removeCallbacks(qualityPoll)
        qualityHandler.post(qualityPoll)
    }

    override fun onStop() {
        qualityHandler.removeCallbacks(qualityPoll)
        SipCallController.removeListener(this)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        val state = SipCallController.currentCallState()
        if (state == SipCallController.STATE_IDLE) {
            finish()
            return
        }
        // Re-render on every resume so the incoming controls show whether the
        // activity was launched from Home or directly by SipCallService.
        render(
            state,
            SipCallController.currentRemoteUri(),
            SipCallController.currentDisplayName(),
            SipCallController.currentDetail(),
        )
        if (state != SipCallController.STATE_INCOMING) {
            SipCallController.refreshCallService()
        }
    }

    override fun onRegistrationState(registered: Boolean, reason: String) {
    }

    override fun onCallState(state: Int, uri: String, name: String, detail: String) {
        runOnUiThread { render(state, uri, name, detail) }
    }

    override fun onMediaActive(active: Boolean, sampleRate: Int) {
    }

    override fun onRecordingState(recording: Boolean) {
        runOnUiThread { updateRecordingUi(recording) }
    }

    override fun onAudioRouteChanged() {
        runOnUiThread {
            bluetoothContainer.visibility =
                if (SipCallController.hasBluetooth()) View.VISIBLE else View.GONE
            bluetooth = SipCallController.isBluetoothOn()
            setToggle(findViewById(R.id.ctrl_speaker), SipCallController.isSpeakerOn())
            setToggle(findViewById(R.id.ctrl_bluetooth), bluetooth)
            updateRouteBadge()
        }
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        moveTaskToBack(true)
    }
}
