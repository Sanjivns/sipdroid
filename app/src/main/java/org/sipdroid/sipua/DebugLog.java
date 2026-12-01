package org.sipdroid.sipua;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.preference.PreferenceManager;
import android.util.Log;
import android.widget.Toast;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * File-backed logger. When the "debug_log" preference is on, every
 * Log.d/i/w/e/v call made through this class is also appended to
 * files/debug/sipdroid.log so the user can share it. When off, it is a
 * transparent pass-through to android.util.Log.
 */
public final class DebugLog {
    public static final String PREF = "debug_log";

    private static final long MAX_BYTES = 1024 * 1024; // 1 MB, then rotate
    private static final Object LOCK = new Object();

    private static volatile boolean enabled;
    private static File logFile;

    private DebugLog() { }

    public static void init(Context context) {
        Context app = context.getApplicationContext();
        File dir = new File(app.getFilesDir(), "debug");
        if (!dir.exists() && !dir.mkdirs()) {
            // no writable storage: logging falls back to logcat only
            enabled = false;
            return;
        }
        logFile = new File(dir, "sipdroid.log");
        enabled = PreferenceManager.getDefaultSharedPreferences(app).getBoolean(PREF, false);
        if (enabled) {
            write("I", "DebugLog", "session started", null);
        }

        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread thread, Throwable throwable) {
                write("FATAL", "Uncaught", thread.getName() + ": " + throwable, throwable);
                if (previous != null) {
                    previous.uncaughtException(thread, throwable);
                }
            }
        });
    }

    public static boolean isEnabled() {
        return enabled;
    }

    public static void setEnabled(boolean on) {
        enabled = on;
        if (on) {
            write("I", "DebugLog", "logging enabled", null);
        }
    }

    private static File logFile(Context context) {
        return new File(new File(context.getApplicationContext().getFilesDir(), "debug"), "sipdroid.log");
    }

    private static void write(String level, String tag, String msg, Throwable tr) {
        if (!enabled || logFile == null) {
            return;
        }
        synchronized (LOCK) {
            PrintWriter pw = null;
            try {
                if (logFile.length() > MAX_BYTES) {
                    File previous = new File(logFile.getParentFile(), "sipdroid.old.log");
                    if (previous.exists() && !previous.delete()) {
                        // ignore; we still rotate below
                    }
                    logFile.renameTo(previous);
                }
                pw = new PrintWriter(new FileWriter(logFile, true));
                String stamp = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
                pw.println(stamp + " " + level + "/" + tag + ": " + msg);
                if (tr != null) {
                    tr.printStackTrace(pw);
                }
                pw.flush();
            } catch (IOException ignored) {
                // logging must never crash the app
            } finally {
                if (pw != null) {
                    pw.close();
                }
            }
        }
    }

    public static int v(String tag, String msg) { write("V", tag, msg, null); return Log.v(tag, msg); }
    public static int v(String tag, String msg, Throwable tr) { write("V", tag, msg, tr); return Log.v(tag, msg, tr); }
    public static int d(String tag, String msg) { write("D", tag, msg, null); return Log.d(tag, msg); }
    public static int d(String tag, String msg, Throwable tr) { write("D", tag, msg, tr); return Log.d(tag, msg, tr); }
    public static int i(String tag, String msg) { write("I", tag, msg, null); return Log.i(tag, msg); }
    public static int i(String tag, String msg, Throwable tr) { write("I", tag, msg, tr); return Log.i(tag, msg, tr); }
    public static int w(String tag, String msg) { write("W", tag, msg, null); return Log.w(tag, msg); }
    public static int w(String tag, String msg, Throwable tr) { write("W", tag, msg, tr); return Log.w(tag, msg, tr); }
    public static int e(String tag, String msg) { write("E", tag, msg, null); return Log.e(tag, msg); }
    public static int e(String tag, String msg, Throwable tr) { write("E", tag, msg, tr); return Log.e(tag, msg, tr); }

    /** Share the current log through the system share sheet. */
    public static void share(Context context) {
        File file = logFile(context);
        if (!file.exists() || file.length() == 0) {
            Toast.makeText(context.getApplicationContext(),
                    "No log yet. Turn on 'Record debug log' and use the app first.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        Uri uri = DebugLogProvider.uri(context);
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("text/plain");
        send.putExtra(Intent.EXTRA_STREAM, uri);
        send.putExtra(Intent.EXTRA_SUBJECT, "Sipdroid debug log");
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        Intent chooser = Intent.createChooser(send, "Share Sipdroid debug log");
        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(chooser);
    }
}