package org.sipdroid.sipua

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Process
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Narrow-band (8 kHz mono PCM16) call audio.
 *
 * The only PCM buffering that happens here is one 20 ms frame in each
 * direction; the Rust core owns jitter, codecs and RTP. There is deliberately
 * no software gain, clipping or mixing.
 */
class SipAudioEngine(context: Context) {

    companion object {
        const val SAMPLE_RATE = 8000
        const val FRAME_SAMPLES = 160
        private const val CHANNEL_IN = AudioFormat.CHANNEL_IN_MONO
        private const val CHANNEL_OUT = AudioFormat.CHANNEL_OUT_MONO
        private const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
    }

    private val appContext = context.applicationContext
    private val audioManager =
        appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val guard = Any()
    private val recorder = SipCallRecorder()

    @Volatile
    private var running = false

    @Volatile
    private var muted = false

    @Volatile
    private var audioEffectsEnabled = true

    @Volatile
    private var speakerOn = false

    @Volatile
    private var bluetoothOn = false

    private var record: AudioRecord? = null
    private var track: AudioTrack? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var recordThread: Thread? = null
    private var trackThread: Thread? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var ringback: ToneGenerator? = null
    private var dtmfGenerator: ToneGenerator? = null

    @Volatile
    private var onRouteChanged: (() -> Unit)? = null

    @Volatile
    private var onAudioFocusLost: (() -> Unit)? = null

    private var deviceCallbackRegistered = false
    private val knownWiredOrUsbIds = mutableSetOf<Int>()

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            val notify: Boolean
            synchronized(guard) {
                var newWired = false
                var newBt = false
                for (device in addedDevices) {
                    if (device.isSink &&
                        isWiredOrUsbOutput(device.type) &&
                        knownWiredOrUsbIds.add(device.id)
                    ) {
                        newWired = true
                    }
                    if (isBluetoothCommDevice(device.type)) {
                        newBt = true
                    }
                }
                if (newWired) {
                    speakerOn = false
                    bluetoothOn = false
                    if (running) applyCommunicationDevice()
                }
                notify = newWired || newBt
            }
            if (notify) onRouteChanged?.invoke()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            val notify: Boolean
            synchronized(guard) {
                var removedWired = false
                var removedBt = false
                for (device in removedDevices) {
                    val wasKnown = knownWiredOrUsbIds.remove(device.id)
                    if (wasKnown || (device.isSink && isWiredOrUsbOutput(device.type))) {
                        removedWired = true
                    }
                    if (isBluetoothCommDevice(device.type)) {
                        removedBt = true
                    }
                }
                if (removedBt && !hasBluetoothHeadsetLocked()) {
                    bluetoothOn = false
                }
                if ((removedWired || removedBt) && running) {
                    applyCommunicationDevice()
                }
                notify = removedWired || removedBt
            }
            if (notify) onRouteChanged?.invoke()
        }
    }

    @Volatile
    private var rxRecentEnv = 0f

    private var txEchoGain = 1f

    fun setOnRouteChangedListener(listener: (() -> Unit)?) {
        onRouteChanged = listener
    }

    fun setOnAudioFocusLostListener(listener: (() -> Unit)?) {
        onAudioFocusLost = listener
    }

    /**
     * Loops a local ringback tone for outgoing calls that get `180 Ringing`
     * without early media. Stopped as soon as any audio arrives or the call
     * leaves the ringing state.
     */
    fun startRingback() {
        synchronized(guard) {
            if (ringback != null) return
            try {
                val generator = ToneGenerator(AudioManager.STREAM_VOICE_CALL, 60)
                generator.startTone(ToneGenerator.TONE_SUP_RINGTONE)
                ringback = generator
            } catch (error: Exception) {
                log("ringback unavailable: ${error.message}")
            }
        }
    }

    fun stopRingback() {
        synchronized(guard) {
            val generator = ringback ?: return
            ringback = null
            try {
                generator.stopTone()
            } catch (_: Exception) {
            }
            try {
                generator.release()
            } catch (_: Exception) {
            }
        }
    }

    /** Short local key tone when tapping digits on the in-call DTMF pad. */
    fun playDtmfFeedback(digit: Char) {
        val tone = when (digit) {
            in '0'..'9' -> ToneGenerator.TONE_DTMF_0 + (digit - '0')
            '*' -> ToneGenerator.TONE_DTMF_S
            '#' -> ToneGenerator.TONE_DTMF_P
            else -> return
        }
        synchronized(guard) {
            val generator = dtmfGenerator ?: try {
                ToneGenerator(AudioManager.STREAM_VOICE_CALL, 80).also { dtmfGenerator = it }
            } catch (error: Exception) {
                log("dtmf tone unavailable: ${error.message}")
                return
            }
            try {
                generator.startTone(tone, 120)
            } catch (error: Exception) {
                log("dtmf tone failed: ${error.message}")
            }
        }
    }

    /** Enters communication mode and starts both directions. */
    fun start() {
        synchronized(guard) {
            // Never let a local ringback overlap real call audio.
            stopRingback()
            if (running) return
            running = true
            rxRecentEnv = 0f
            txEchoGain = 1f
            try {
                requestCallAudioFocus()
                @Suppress("DEPRECATION")
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                registerDeviceCallback()
                applyCommunicationDevice()
                createTrack()
                createRecord()
                if (record == null || track == null) {
                    running = false
                    releaseRecord()
                    releaseTrack()
                    restoreNormalModeSafely()
                    return
                }
                startThreads()
            } catch (error: Exception) {
                log("audio start failed: ${error.message}")
                running = false
                releaseRecord()
                releaseTrack()
                restoreNormalModeSafely()
            }
        }
    }

    /** Stops the tracks but keeps communication mode and the chosen route. */
    fun stop() {
        synchronized(guard) {
            running = false
            rxRecentEnv = 0f
            txEchoGain = 1f
            stopThreads()
            releaseRecord()
            releaseTrack()
        }
    }

    /** Full teardown: clears the communication device and restores normal mode. */
    fun release() {
        synchronized(guard) {
            running = false
            rxRecentEnv = 0f
            txEchoGain = 1f
            stopRingback()
            dtmfGenerator?.let { generator ->
                try {
                    generator.release()
                } catch (_: Exception) {
                }
            }
            dtmfGenerator = null
            stopThreads()
            recorder.stop()
            releaseRecord()
            releaseTrack()
            muted = false
            SipNative.setMuted(false)
            speakerOn = false
            bluetoothOn = false
            restoreNormalModeSafely()
        }
    }

    fun setSpeaker(on: Boolean) {
        synchronized(guard) {
            speakerOn = on
            if (on) bluetoothOn = false
            if (running) applyCommunicationDevice()
        }
    }

    fun isSpeakerOn(): Boolean = speakerOn

    fun setBluetooth(on: Boolean) {
        synchronized(guard) {
            bluetoothOn = on
            if (on) speakerOn = false
            if (running) applyCommunicationDevice()
        }
    }

    fun isBluetoothOn(): Boolean = bluetoothOn

    /** Human-readable label of the audio output currently in use. */
    fun activeRouteLabel(): String = synchronized(guard) {
        when {
            bluetoothOn -> "Bluetooth"
            speakerOn -> "Speaker"
            hasUsbOutputLocked() -> "USB-C"
            hasWiredOutputLocked() -> "Headset"
            else -> "Earpiece"
        }
    }

    private fun hasUsbOutputLocked(): Boolean =
        audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
            it.isSink &&
                (it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_USB_DEVICE)
        }

    private fun hasWiredOutputLocked(): Boolean =
        audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
            it.isSink &&
                (it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES)
        }

    fun hasBluetoothHeadset(): Boolean = synchronized(guard) {
        hasBluetoothHeadsetLocked()
    }

    private fun hasBluetoothHeadsetLocked(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager.availableCommunicationDevices.any { isBluetoothCommDevice(it.type) }
        } else {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
                isBluetoothCommDevice(it.type)
            }
        }

    private fun isWiredOrUsbOutput(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            type == AudioDeviceInfo.TYPE_USB_DEVICE ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES

    private fun isBluetoothCommDevice(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                type == AudioDeviceInfo.TYPE_BLE_HEADSET)

    private fun registerDeviceCallback() {
        if (deviceCallbackRegistered) return
        knownWiredOrUsbIds.clear()
        audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter { it.isSink && isWiredOrUsbOutput(it.type) }
            .mapTo(knownWiredOrUsbIds) { it.id }
        audioManager.registerAudioDeviceCallback(deviceCallback, null)
        deviceCallbackRegistered = true
    }

    private fun unregisterDeviceCallback() {
        if (!deviceCallbackRegistered) return
        audioManager.unregisterAudioDeviceCallback(deviceCallback)
        knownWiredOrUsbIds.clear()
        deviceCallbackRegistered = false
    }

    /** Mute is implemented in the Rust RTP sender as comfort silence. */
    fun setMuted(muted: Boolean) {
        this.muted = muted
        SipNative.setMuted(muted)
    }

    fun startRecording(number: String): String? =
        recorder.start(appContext, number)

    fun stopRecording(): String? =
        recorder.stop()

    fun isRecording(): Boolean = recorder.isRecording()

    fun setAudioEffectsEnabled(enabled: Boolean) {
        synchronized(guard) {
            audioEffectsEnabled = enabled
            if (enabled && running && echoCanceler == null && noiseSuppressor == null) {
                val sessionId = record?.audioSessionId ?: 0
                if (sessionId != 0) attachEffects(sessionId)
            }
            try {
                echoCanceler?.enabled = enabled
            } catch (_: Exception) {
            }
            try {
                noiseSuppressor?.enabled = enabled
            } catch (_: Exception) {
            }
            updateRecorderDucking()
        }
    }

    private fun createRecord() {
        val buffer = recordBufferSize(AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_IN, ENCODING))
        val created = try {
            @SuppressLint("MissingPermission")
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                SAMPLE_RATE,
                CHANNEL_IN,
                ENCODING,
                buffer,
            )
        } catch (error: Exception) {
            log("AudioRecord unavailable: ${error.message}")
            null
        }
        if (created == null || created.state != AudioRecord.STATE_INITIALIZED) {
            created?.release()
            running = false
            return
        }
        record = created
        attachEffects(created.audioSessionId)
    }

    private fun createTrack() {
        val buffer = bufferSize(AudioTrack.getMinBufferSize(SAMPLE_RATE, CHANNEL_OUT, ENCODING))
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val created = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                AudioTrack.Builder()
                    .setAudioAttributes(attributes)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(ENCODING)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(CHANNEL_OUT)
                            .build()
                    )
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(buffer)
                    .build()
            } else {
                @Suppress("DEPRECATION")
                AudioTrack(
                    AudioManager.STREAM_VOICE_CALL,
                    SAMPLE_RATE,
                    CHANNEL_OUT,
                    ENCODING,
                    buffer,
                    AudioTrack.MODE_STREAM,
                )
            }
        } catch (error: Exception) {
            log("AudioTrack unavailable: ${error.message}")
            null
        }
        if (created == null || created.state != AudioTrack.STATE_INITIALIZED) {
            created?.release()
            running = false
            return
        }
        track = created
    }

    private fun bufferSize(minimum: Int): Int =
        max(if (minimum > 0) minimum else 0, FRAME_SAMPLES * 2 * 4)

    private fun recordBufferSize(minimum: Int): Int =
        max(if (minimum > 0) minimum else 0, FRAME_SAMPLES * 2 * 8)

    private fun attachEffects(sessionId: Int) {
        if (sessionId == 0 || !audioEffectsEnabled) return
        try {
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(sessionId)?.apply {
                    enabled = audioEffectsEnabled
                }
            }
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(sessionId)?.apply {
                    enabled = audioEffectsEnabled
                }
            }
            log("effects attached: aec=${echoCanceler?.enabled} ns=${noiseSuppressor?.enabled}")
        } catch (error: Exception) {
            log("audio effects unavailable: ${error.message}")
        }
        updateRecorderDucking()
    }

    private fun requestCallAudioFocus() {
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val listener = AudioManager.OnAudioFocusChangeListener { change ->
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS,
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                -> onAudioFocusLost?.invoke()
                else -> {}
            }
        }
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attributes)
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener(listener)
            .build()
        audioFocusRequest = req
        audioManager.requestAudioFocus(req)
    }

    private fun abandonCallAudioFocus() {
        audioFocusRequest?.let { req ->
            audioManager.abandonAudioFocusRequest(req)
        }
        audioFocusRequest = null
    }

    private fun startThreads() {
        val input = record ?: return
        val output = track ?: return
        val playbackReady = CountDownLatch(1)
        trackThread = object : Thread("sip-rx") {
            override fun run() {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                val frame = ShortArray(FRAME_SAMPLES)
                val silence = ShortArray(FRAME_SAMPLES)
                try {
                    for (i in 0 until 3) {
                        output.write(silence, 0, FRAME_SAMPLES)
                    }
                    output.play()
                } catch (error: Exception) {
                    log("AudioTrack play failed: ${error.message}")
                    return
                } finally {
                    playbackReady.countDown()
                }
                var lastUnderruns = output.underrunCount
                while (running) {
                    val count = SipNative.readRxPcm(frame, FRAME_SAMPLES)
                    try {
                        if (count > 0) {
                            val rxRms = frameRms(frame, count)
                            rxRecentEnv = max(rxRms, rxRecentEnv * 0.82f)
                            output.write(frame, 0, count)
                            if (recorder.isRecording()) {
                                recorder.feedRx(frame, count)
                            }
                        } else {
                            rxRecentEnv *= 0.82f
                            output.write(silence, 0, FRAME_SAMPLES)
                            if (recorder.isRecording()) {
                                recorder.feedRx(silence, FRAME_SAMPLES)
                            }
                        }
                        val nowUnderruns = output.underrunCount
                        if (nowUnderruns > lastUnderruns) {
                            log("AudioTrack underruns: $lastUnderruns -> $nowUnderruns")
                            lastUnderruns = nowUnderruns
                        }
                    } catch (error: Exception) {
                        break
                    }
                }
                try {
                    output.pause()
                    output.flush()
                } catch (_: Exception) {
                }
            }
        }.also { it.start() }

        recordThread = object : Thread("sip-tx") {
            override fun run() {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                val frame = ShortArray(FRAME_SAMPLES)
                val silenceTx = ShortArray(FRAME_SAMPLES)
                try {
                    playbackReady.await(200, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                }
                try {
                    input.startRecording()
                } catch (error: Exception) {
                    log("AudioRecord start failed: ${error.message}")
                    return
                }
                while (running) {
                    val read = try {
                        input.read(frame, 0, FRAME_SAMPLES)
                    } catch (error: Exception) {
                        -1
                    }
                    if (read > 0) {
                        if (!muted && speakerOn && audioEffectsEnabled && echoCanceler?.enabled != true) {
                            val txRms = frameRms(frame, read)
                            val rxEnv = rxRecentEnv
                            val targetGain = if (rxEnv > 500f && txRms < rxEnv * 0.28f && txRms < 1800f) {
                                0.12f
                            } else {
                                1.0f
                            }
                            for (i in 0 until read) {
                                txEchoGain += (targetGain - txEchoGain) * 0.06f
                                if (txEchoGain < 0.999f) {
                                    frame[i] = (frame[i] * txEchoGain).toInt().coerceIn(-32768, 32767).toShort()
                                }
                            }
                        } else {
                            txEchoGain = 1f
                        }
                        SipNative.writeTxPcm(frame, read)
                        if (recorder.isRecording()) {
                            recorder.feedTx(if (muted) silenceTx else frame, read)
                        }
                    } else if (read < 0) {
                        break
                    }
                }
                try {
                    input.stop()
                } catch (_: Exception) {
                }
            }
        }.also { it.start() }
    }

    private fun stopThreads() {
        running = false
        try {
            record?.stop()
        } catch (_: Exception) {
        }
        try {
            track?.pause()
            track?.flush()
        } catch (_: Exception) {
        }
        join(recordThread)
        join(trackThread)
        recordThread = null
        trackThread = null
    }

    private fun join(thread: Thread?) {
        try {
            thread?.join(500)
        } catch (_: InterruptedException) {
        }
    }

    private fun releaseRecord() {
        echoCanceler?.release()
        noiseSuppressor?.release()
        echoCanceler = null
        noiseSuppressor = null
        record?.release()
        record = null
    }

    private fun releaseTrack() {
        track?.release()
        track = null
    }

    private fun applyCommunicationDevice() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val devices = audioManager.availableCommunicationDevices
            val btDevice = if (bluetoothOn) {
                devices.firstOrNull { isBluetoothCommDevice(it.type) }
            } else {
                null
            }
            val speakerDevice = if (btDevice == null && speakerOn) {
                devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            } else {
                null
            }
            if (btDevice != null) {
                val ok = audioManager.setCommunicationDevice(btDevice)
                log("audio route -> comm type=${btDevice.type} name=${btDevice.productName} ok=$ok")
                return
            }
            if (speakerDevice != null) {
                val ok = audioManager.setCommunicationDevice(speakerDevice)
                log("audio route -> comm type=${speakerDevice.type} name=${speakerDevice.productName} ok=$ok")
                return
            }
            val wiredPriority = intArrayOf(
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_USB_DEVICE,
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            )
            var wiredDevice: AudioDeviceInfo? = null
            for (type in wiredPriority) {
                wiredDevice = devices.firstOrNull { it.type == type }
                if (wiredDevice != null) break
            }
            if (wiredDevice != null) {
                val ok = audioManager.setCommunicationDevice(wiredDevice)
                log("audio route -> comm type=${wiredDevice.type} name=${wiredDevice.productName} ok=$ok")
                if (!ok) {
                    audioManager.clearCommunicationDevice()
                }
            } else if (audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                    .any { it.isSink && isWiredOrUsbOutput(it.type) }
            ) {
                audioManager.clearCommunicationDevice()
                log("audio route -> system default (wired/USB output detected)")
            } else {
                val earpiece = devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
                if (earpiece != null) {
                    val ok = audioManager.setCommunicationDevice(earpiece)
                    log("audio route -> comm type=${earpiece.type} name=${earpiece.productName} ok=$ok")
                }
            }
        } else {
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = speakerOn
            if (bluetoothOn) {
                @Suppress("DEPRECATION")
                try {
                    audioManager.startBluetoothSco()
                    audioManager.isBluetoothScoOn = true
                } catch (_: Exception) {
                }
            } else {
                @Suppress("DEPRECATION")
                try {
                    audioManager.stopBluetoothSco()
                    audioManager.isBluetoothScoOn = false
                } catch (_: Exception) {
                }
            }
        }
        updateRecorderDucking()
    }

    private fun frameRms(samples: ShortArray, len: Int): Float {
        if (len <= 0) return 0f
        var sumSq = 0.0
        for (i in 0 until len) {
            val s = samples[i].toDouble()
            sumSq += s * s
        }
        return sqrt(sumSq / len).toFloat()
    }

    private fun restoreNormalMode() {
        unregisterDeviceCallback()
        abandonCallAudioFocus()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager.clearCommunicationDevice()
        } else {
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = false
        }
        @Suppress("DEPRECATION")
        audioManager.mode = AudioManager.MODE_NORMAL
    }

    private fun restoreNormalModeSafely() {
        try {
            restoreNormalMode()
        } catch (error: Exception) {
            log("audio restore failed: ${error.message}")
        }
    }

    /**
     * The recorder should only duck TX during double-talk when the speaker
     * feeds back into the mic and no hardware AEC is masking it; on earpiece,
     * wired, Bluetooth or AEC-enabled speakerphone full-duplex stays intact.
     */
    private fun updateRecorderDucking() {
        recorder.applyEchoDucking = speakerOn && echoCanceler?.enabled != true
    }

    private fun log(message: String) {
        android.util.Log.w("SipdroidAudio", message)
    }
}
