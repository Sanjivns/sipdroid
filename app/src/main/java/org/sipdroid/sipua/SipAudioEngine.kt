package org.sipdroid.sipua

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Process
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

    @Volatile
    private var rxRecentEnv = 0f

    private var txEchoGain = 1f

    /** Enters communication mode and starts both directions. */
    fun start() {
        synchronized(guard) {
            if (running) return
            running = true
            rxRecentEnv = 0f
            txEchoGain = 1f
            try {
                requestCallAudioFocus()
                @Suppress("DEPRECATION")
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                applyCommunicationDevice()
                createRecord()
                createTrack()
                if (record == null || track == null) {
                    running = false
                    releaseRecord()
                    releaseTrack()
                    return
                }
                startThreads()
            } catch (error: Exception) {
                log("audio start failed: ${error.message}")
                running = false
                releaseRecord()
                releaseTrack()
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
            stopThreads()
            recorder.stop()
            releaseRecord()
            releaseTrack()
            muted = false
            SipNative.setMuted(false)
            speakerOn = false
            bluetoothOn = false
            try {
                restoreNormalMode()
            } catch (error: Exception) {
                log("audio release failed: ${error.message}")
            }
        }
    }

    fun setSpeaker(on: Boolean) {
        synchronized(guard) {
            speakerOn = on
            if (on) bluetoothOn = false
            if (running) {
                applyCommunicationDevice()
                resetEchoCanceler()
            }
        }
    }

    fun isSpeakerOn(): Boolean = speakerOn

    fun setBluetooth(on: Boolean) {
        synchronized(guard) {
            bluetoothOn = on
            if (on) speakerOn = false
            if (running) {
                applyCommunicationDevice()
                resetEchoCanceler()
            }
        }
    }

    fun isBluetoothOn(): Boolean = bluetoothOn

    fun hasBluetoothHeadset(): Boolean = synchronized(guard) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager.availableCommunicationDevices.any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            }
        } else {
            false
        }
    }

    /** Mute is implemented in the Rust RTP sender as comfort silence. */
    fun setMuted(muted: Boolean) {
        this.muted = muted
        SipNative.setMuted(muted)
    }

    fun startRecording(number: String): String? = synchronized(guard) {
        recorder.start(appContext, number)
    }

    fun stopRecording(): String? = synchronized(guard) {
        recorder.stop()
    }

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
        }
    }

    private fun createRecord() {
        val buffer = bufferSize(AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_IN, ENCODING))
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
    }

    private fun resetEchoCanceler() {
        if (!audioEffectsEnabled) return
        try {
            if (echoCanceler == null) {
                val sessionId = record?.audioSessionId ?: 0
                if (sessionId != 0) attachEffects(sessionId)
                return
            }
            echoCanceler?.enabled = false
            echoCanceler?.enabled = true
        } catch (error: Exception) {
            log("AEC reset failed: ${error.message}")
        }
    }

    private fun requestCallAudioFocus() {
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attributes)
            .setAcceptsDelayedFocusGain(false)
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
        recordThread = object : Thread("sip-tx") {
            override fun run() {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                val frame = ShortArray(FRAME_SAMPLES)
                val silenceTx = ShortArray(FRAME_SAMPLES)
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
                        if (!muted && speakerOn && audioEffectsEnabled) {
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
                }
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
            val desired = when {
                bluetoothOn && devices.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO } ->
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                speakerOn -> AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                else -> AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
            }
            devices.firstOrNull { it.type == desired }?.let {
                audioManager.setCommunicationDevice(it)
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

    private fun log(message: String) {
        android.util.Log.w("SipdroidAudio", message)
    }
}
