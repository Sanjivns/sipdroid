package org.sipdroid.sipua

import android.content.Context
import android.content.Intent
import android.widget.Toast
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Captures this process's logcat output (Kotlin, Rust `SipCore` and legacy
 * Java logs) into the file served by [DebugLogProvider] while the debug
 * toggle is on. The user can stop it and share the file with the developer.
 */
object SipAppLogs {

    private const val PREFS = "sipdroid_native"
    private const val KEY_ENABLED = "app_log_capture"

    @Volatile
    private var process: java.lang.Process? = null

    @Volatile
    private var worker: Thread? = null

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, false)

    fun isCapturing(): Boolean = process != null

    fun logFile(context: Context): File =
        File(File(context.applicationContext.filesDir, "debug"), "sipdroid.log")

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
        if (enabled) start(context) else stop()
    }

    /** Restarts capture at process launch when the toggle is still on. */
    fun startIfEnabled(context: Context) {
        if (isEnabled(context)) start(context)
    }

    fun start(context: Context) {
        if (process != null) return
        val app = context.applicationContext
        val file = logFile(app)
        file.parentFile?.mkdirs()
        // Start every capture session with a clean file so stale legacy logs
        // from earlier days do not bury the new capture.
        runCatching { file.delete() }
        try {
            val proc = Runtime.getRuntime().exec(
                arrayOf("logcat", "-v", "time", "--pid=${android.os.Process.myPid()}"),
            )
            process = proc
            worker = Thread({
                try {
                    proc.inputStream.bufferedReader().use { reader ->
                        FileOutputStream(file, true).bufferedWriter().use { writer ->
                            val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                                .format(Date())
                            writer.write("---- Sipdroid log capture started $stamp ----\n")
                            val buffer = CharArray(8192)
                            while (true) {
                                val read = reader.read(buffer)
                                if (read <= 0) break
                                writer.write(buffer, 0, read)
                                writer.flush()
                            }
                        }
                    }
                } catch (_: Exception) {
                    // logcat was stopped or the process ended; nothing to do.
                }
            }, "sip-app-logs").also { it.start() }
        } catch (error: Exception) {
            android.util.Log.w("SipAppLogs", "logcat unavailable: ${error.message}")
            process = null
            worker = null
        }
    }

    fun stop() {
        val proc = process ?: return
        process = null
        runCatching { proc.destroy() }
        val thread = worker
        worker = null
        try {
            thread?.join(500)
        } catch (_: InterruptedException) {
        }
    }

    /** Stops capture, empties the log file, and resumes capture if it was on. */
    fun clear(context: Context) {
        val wasEnabled = isEnabled(context)
        stop()
        runCatching { logFile(context).delete() }
        if (wasEnabled) start(context)
    }

    /** Shares the current file; capture may keep running afterwards. */
    fun share(context: Context) {
        val file = logFile(context)
        if (!file.exists() || file.length() == 0L) {
            Toast.makeText(
                context,
                "No logs yet. Turn on 'Record app logs', reproduce the issue, then share.",
                Toast.LENGTH_LONG,
            ).show()
            return
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, DebugLogProvider.uri(context))
            putExtra(Intent.EXTRA_SUBJECT, "Sipdroid app logs")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(send, "Share Sipdroid app logs")
        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(chooser)
    }
}
