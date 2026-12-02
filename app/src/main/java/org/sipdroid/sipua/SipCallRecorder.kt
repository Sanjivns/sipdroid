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
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Non-blocking two-way 8 kHz 16-bit mono PCM WAV call recorder.
 *
 * Audio threads enqueue copies of 20 ms TX/RX frames into bounded queues and
 * never block on disk I/O; a background writer mixes and writes the WAV file.
 */
class SipCallRecorder {

    companion object {
        private const val SAMPLE_RATE = 8000
        private const val CHANNELS = 1
        private const val BITS_PER_SAMPLE = 16
        private const val WAV_HEADER_BYTES = 44L
        private const val QUEUE_CAPACITY = 64

        fun recordingsDir(context: Context): File =
            File(context.applicationContext.filesDir, "recordings").apply { mkdirs() }

        private fun sanitizeNumber(raw: String): String {
            val cleaned = raw.trim().replace(Regex("[^A-Za-z0-9+_-]"), "_")
            return cleaned.take(32).ifEmpty { "unknown" }
        }
    }

    private val lock = Any()
    private val txQueue = ArrayBlockingQueue<ShortArray>(QUEUE_CAPACITY)
    private val rxQueue = ArrayBlockingQueue<ShortArray>(QUEUE_CAPACITY)

    @Volatile
    private var recording = false

    private var activeFile: File? = null
    private var writerThread: Thread? = null

    fun isRecording(): Boolean = recording

    /** Starts recording into a new WAV file. Returns the file path or null on error. */
    fun start(context: Context, number: String): String? = synchronized(lock) {
        if (recording) return activeFile?.absolutePath
        txQueue.clear()
        rxQueue.clear()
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
        synchronized(lock) {
            if (!recording && writerThread == null) return null
            recording = false
            thread = writerThread
            file = activeFile
            writerThread = null
            activeFile = null
        }
        try {
            thread?.join(1500)
        } catch (_: InterruptedException) {
        }
        txQueue.clear()
        rxQueue.clear()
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
        val copy = samples.copyOf(len.coerceAtMost(samples.size))
        if (!txQueue.offer(copy)) {
            txQueue.poll()
            txQueue.offer(copy)
        }
    }

    /** Non-blocking feed from the RX AudioTrack thread. */
    fun feedRx(samples: ShortArray, len: Int) {
        if (!recording || len <= 0) return
        val copy = samples.copyOf(len.coerceAtMost(samples.size))
        if (!rxQueue.offer(copy)) {
            rxQueue.poll()
            rxQueue.offer(copy)
        }
    }

    private fun writeLoop(file: File, out: BufferedOutputStream) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        var dataBytes = 0L
        var byteBuf = ByteArray(SipAudioEngine.FRAME_SAMPLES * 2)
        try {
            while (recording || !rxQueue.isEmpty() || !txQueue.isEmpty()) {
                val rx = rxQueue.poll(25, TimeUnit.MILLISECONDS)
                val tx = txQueue.poll()
                if (rx == null && tx == null) continue
                val frameLen = maxOf(rx?.size ?: 0, tx?.size ?: 0)
                if (frameLen == 0) continue
                val needed = frameLen * 2
                if (byteBuf.size < needed) {
                    byteBuf = ByteArray(needed)
                }
                for (i in 0 until frameLen) {
                    val txSample = if (tx != null && i < tx.size) tx[i].toInt() else 0
                    val rxSample = if (rx != null && i < rx.size) rx[i].toInt() else 0
                    val mixed = (txSample + rxSample).coerceIn(-32768, 32767)
                    val offset = i * 2
                    byteBuf[offset] = (mixed and 0xFF).toByte()
                    byteBuf[offset + 1] = ((mixed ushr 8) and 0xFF).toByte()
                }
                out.write(byteBuf, 0, needed)
                dataBytes += needed.toLong()
            }
            out.flush()
        } catch (error: Exception) {
            Log.w("SipCallRecorder", "recording write failed: ${error.message}")
        } finally {
            runCatching { out.close() }
        }
        finalizeWav(file, dataBytes)
    }

    private fun writePlaceholderHeader(out: BufferedOutputStream) {
        val byteRate = SAMPLE_RATE * CHANNELS * (BITS_PER_SAMPLE / 8)
        val blockAlign = CHANNELS * (BITS_PER_SAMPLE / 8)
        val header = ByteArray(44)
        // RIFF chunk descriptor
        header[0] = 'R'.code.toByte(); header[1] = 'I'.code.toByte()
        header[2] = 'F'.code.toByte(); header[3] = 'F'.code.toByte()
        writeLeInt(header, 4, 36)
        header[8] = 'W'.code.toByte(); header[9] = 'A'.code.toByte()
        header[10] = 'V'.code.toByte(); header[11] = 'E'.code.toByte()
        // fmt sub-chunk
        header[12] = 'f'.code.toByte(); header[13] = 'm'.code.toByte()
        header[14] = 't'.code.toByte(); header[15] = ' '.code.toByte()
        writeLeInt(header, 16, 16) // PCM subchunk size
        writeLeShort(header, 20, 1) // AudioFormat = PCM
        writeLeShort(header, 22, CHANNELS)
        writeLeInt(header, 24, SAMPLE_RATE)
        writeLeInt(header, 28, byteRate)
        writeLeShort(header, 32, blockAlign)
        writeLeShort(header, 34, BITS_PER_SAMPLE)
        // data sub-chunk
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
