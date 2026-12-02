package org.sipdroid.sipua

import android.content.Context
import android.os.Process
import android.util.Log
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Non-blocking two-way 8 kHz 16-bit mono PCM WAV call recorder.
 *
 * Audio threads write into fixed circular sample rings without allocation or
 * disk I/O; a background writer mixes fixed 20 ms (160-sample) chunks into a
 * valid WAV file so slight TX/RX jitter never causes stutter.
 */
class SipCallRecorder {

    companion object {
        private const val SAMPLE_RATE = 8000
        private const val CHANNELS = 1
        private const val BITS_PER_SAMPLE = 16
        private const val FRAME_SAMPLES = SipAudioEngine.FRAME_SAMPLES
        private const val WAV_HEADER_BYTES = 44L
        private const val RING_CAPACITY = SAMPLE_RATE // 1.0 s per direction
        private const val LEAD_THRESHOLD = FRAME_SAMPLES * 3 // 60 ms

        fun recordingsDir(context: Context): File =
            File(context.applicationContext.filesDir, "recordings").apply { mkdirs() }

        private fun sanitizeNumber(raw: String): String {
            val cleaned = raw.trim().replace(Regex("[^A-Za-z0-9+_-]"), "_")
            return cleaned.take(32).ifEmpty { "unknown" }
        }
    }

    private class SampleRing(private val capacity: Int) {
        private val buffer = ShortArray(capacity)
        private var readPos = 0
        private var writePos = 0
        private var count = 0

        fun available(): Int = count

        fun clear() {
            readPos = 0
            writePos = 0
            count = 0
        }

        fun write(src: ShortArray, len: Int) {
            val total = len.coerceIn(0, src.size)
            if (total == 0) return
            val srcOffset = if (total > capacity) total - capacity else 0
            val copyCount = total - srcOffset
            val overflow = (count + copyCount) - capacity
            if (overflow > 0) {
                readPos = (readPos + overflow) % capacity
                count -= overflow
            }
            val first = minOf(copyCount, capacity - writePos)
            System.arraycopy(src, srcOffset, buffer, writePos, first)
            val second = copyCount - first
            if (second > 0) {
                System.arraycopy(src, srcOffset + first, buffer, 0, second)
            }
            writePos = (writePos + copyCount) % capacity
            count += copyCount
        }

        fun read(dst: ShortArray, requested: Int): Int {
            val toRead = requested.coerceAtMost(count).coerceAtMost(dst.size)
            if (toRead <= 0) return 0
            val first = minOf(toRead, capacity - readPos)
            System.arraycopy(buffer, readPos, dst, 0, first)
            val second = toRead - first
            if (second > 0) {
                System.arraycopy(buffer, 0, dst, first, second)
            }
            readPos = (readPos + toRead) % capacity
            count -= toRead
            return toRead
        }
    }

    private val lifecycleLock = Any()
    private val ringLock = Any()
    private val txRing = SampleRing(RING_CAPACITY)
    private val rxRing = SampleRing(RING_CAPACITY)

    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private fun notifyLock() {
        (ringLock as java.lang.Object).notifyAll()
    }

    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private fun waitLock(ms: Long) {
        (ringLock as java.lang.Object).wait(ms)
    }

    @Volatile
    private var recording = false

    private var activeFile: File? = null
    private var writerThread: Thread? = null

    fun isRecording(): Boolean = recording

    /** Starts recording into a new WAV file. Returns the file path or null on error. */
    fun start(context: Context, number: String): String? = synchronized(lifecycleLock) {
        if (recording) return activeFile?.absolutePath
        synchronized(ringLock) {
            txRing.clear()
            rxRing.clear()
        }
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val dir = recordingsDir(context)
        val file = File(dir, "call_${timestamp}_${sanitizeNumber(number)}.wav")
        return try {
            val out = BufferedOutputStream(FileOutputStream(file), 8192)
            writePlaceholderHeader(out)
            out.flush()
            activeFile = file
            recording = true
            writerThread = Thread({ writeLoop(file, out) }, "sip-recorder").also {
                it.start()
            }
            file.absolutePath
        } catch (error: Exception) {
            Log.w("SipCallRecorder", "failed to start recording: ${error.message}")
            runCatching { file.delete() }
            activeFile = null
            recording = false
            null
        }
    }

    /** Stops recording and finalizes the WAV header. Returns the path if non-empty. */
    fun stop(): String? {
        val thread: Thread?
        val file: File?
        synchronized(lifecycleLock) {
            if (!recording && writerThread == null) return null
            recording = false
            synchronized(ringLock) {
                notifyLock()
            }
            thread = writerThread
            file = activeFile
            writerThread = null
            activeFile = null
        }
        try {
            thread?.join(1500)
        } catch (_: InterruptedException) {
        }
        synchronized(ringLock) {
            txRing.clear()
            rxRing.clear()
        }
        return if (file != null && file.exists() && file.length() > WAV_HEADER_BYTES) {
            file.absolutePath
        } else {
            runCatching { file?.delete() }
            null
        }
    }

    /** Non-blocking feed from the TX AudioRecord thread. */
    fun feedTx(samples: ShortArray, len: Int) {
        if (!recording || len <= 0) return
        synchronized(ringLock) {
            if (!recording) return
            txRing.write(samples, len)
            notifyLock()
        }
    }

    /** Non-blocking feed from the RX AudioTrack thread. */
    fun feedRx(samples: ShortArray, len: Int) {
        if (!recording || len <= 0) return
        synchronized(ringLock) {
            if (!recording) return
            rxRing.write(samples, len)
            notifyLock()
        }
    }

    private fun writeLoop(file: File, out: BufferedOutputStream) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        var dataBytes = 0L
        var rxHangoverEnv = 0f
        var txMixGain = 1f
        val txBuf = ShortArray(FRAME_SAMPLES)
        val rxBuf = ShortArray(FRAME_SAMPLES)
        val byteBuf = ByteArray(FRAME_SAMPLES * 2)
        try {
            while (true) {
                var txRead = 0
                var rxRead = 0
                synchronized(ringLock) {
                    while (recording && !readyToDrainLocked()) {
                        waitLock(40)
                    }
                    val txAvail = txRing.available()
                    val rxAvail = rxRing.available()
                    if (txAvail == 0 && rxAvail == 0) {
                        if (!recording) return@synchronized
                    } else if (recording) {
                        if (txAvail >= FRAME_SAMPLES) txRead = txRing.read(txBuf, FRAME_SAMPLES)
                        if (rxAvail >= FRAME_SAMPLES) rxRead = rxRing.read(rxBuf, FRAME_SAMPLES)
                    } else {
                        txRead = txRing.read(txBuf, FRAME_SAMPLES)
                        rxRead = rxRing.read(rxBuf, FRAME_SAMPLES)
                    }
                }

                if (txRead == 0 && rxRead == 0) {
                    if (!recording) break else continue
                }
                val frameLen = if (recording) FRAME_SAMPLES else maxOf(txRead, rxRead)
                val rxRms = frameRms(rxBuf, rxRead)
                val txRms = frameRms(txBuf, txRead)
                rxHangoverEnv = max(rxRms, rxHangoverEnv * 0.82f)
                val targetTxGain = if (rxHangoverEnv > 450f && txRms < rxHangoverEnv * 0.35f && txRms < 1800f) {
                    0.08f
                } else {
                    1.0f
                }
                for (i in 0 until frameLen) {
                    txMixGain += (targetTxGain - txMixGain) * 0.08f
                    val txSample = if (i < txRead) txBuf[i] * txMixGain else 0f
                    val rxSample = if (i < rxRead) rxBuf[i].toFloat() else 0f
                    val mixed = softLimit((txSample + rxSample) * 0.88f)
                    val offset = i * 2
                    byteBuf[offset] = (mixed and 0xFF).toByte()
                    byteBuf[offset + 1] = ((mixed ushr 8) and 0xFF).toByte()
                }
                out.write(byteBuf, 0, frameLen * 2)
                dataBytes += (frameLen * 2).toLong()
            }
            out.flush()
        } catch (error: Exception) {
            Log.w("SipCallRecorder", "recording write failed: ${error.message}")
        } finally {
            runCatching { out.close() }
        }
        finalizeWav(file, dataBytes)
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

    private fun softLimit(sample: Float): Int {
        val threshold = 28000f
        val mag = abs(sample)
        val limited = if (mag <= threshold) {
            sample
        } else {
            val excess = mag - threshold
            val knee = threshold + excess * (4767f / (excess + 4767f))
            if (sample < 0f) -knee else knee
        }
        return limited.roundToInt().coerceIn(-32768, 32767)
    }

    private fun readyToDrainLocked(): Boolean {
        val txAvail = txRing.available()
        val rxAvail = rxRing.available()
        return (txAvail >= FRAME_SAMPLES && rxAvail >= FRAME_SAMPLES) ||
            txAvail >= LEAD_THRESHOLD ||
            rxAvail >= LEAD_THRESHOLD
    }

    private fun writePlaceholderHeader(out: BufferedOutputStream) {
        val byteRate = SAMPLE_RATE * CHANNELS * (BITS_PER_SAMPLE / 8)
        val blockAlign = CHANNELS * (BITS_PER_SAMPLE / 8)
        val header = ByteArray(44)
        header[0] = 'R'.code.toByte(); header[1] = 'I'.code.toByte()
        header[2] = 'F'.code.toByte(); header[3] = 'F'.code.toByte()
        writeLeInt(header, 4, 36)
        header[8] = 'W'.code.toByte(); header[9] = 'A'.code.toByte()
        header[10] = 'V'.code.toByte(); header[11] = 'E'.code.toByte()
        header[12] = 'f'.code.toByte(); header[13] = 'm'.code.toByte()
        header[14] = 't'.code.toByte(); header[15] = ' '.code.toByte()
        writeLeInt(header, 16, 16)
        writeLeShort(header, 20, 1)
        writeLeShort(header, 22, CHANNELS)
        writeLeInt(header, 24, SAMPLE_RATE)
        writeLeInt(header, 28, byteRate)
        writeLeShort(header, 32, blockAlign)
        writeLeShort(header, 34, BITS_PER_SAMPLE)
        header[36] = 'd'.code.toByte(); header[37] = 'a'.code.toByte()
        header[38] = 't'.code.toByte(); header[39] = 'a'.code.toByte()
        writeLeInt(header, 40, 0)
        out.write(header)
    }

    private fun finalizeWav(file: File, dataBytes: Long) {
        if (dataBytes <= 0L) {
            runCatching { file.delete() }
            return
        }
        try {
            RandomAccessFile(file, "rw").use { raf ->
                val riffSize = (36L + dataBytes).coerceAtMost(0x7FFF_FFFFL).toInt()
                val dataSize = dataBytes.coerceAtMost(0x7FFF_FFFFL).toInt()
                val buf = ByteArray(4)
                raf.seek(4)
                writeLeInt(buf, 0, riffSize)
                raf.write(buf)
                raf.seek(40)
                writeLeInt(buf, 0, dataSize)
                raf.write(buf)
            }
        } catch (error: Exception) {
            Log.w("SipCallRecorder", "failed to finalize WAV header: ${error.message}")
        }
    }

    private fun writeLeInt(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        buf[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    private fun writeLeShort(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }
}
