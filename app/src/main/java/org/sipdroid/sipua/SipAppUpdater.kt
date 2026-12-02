package org.sipdroid.sipua

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * In-app updater backed by GitHub Releases (`Sanjivns/sipdroid`) with background auto-download.
 */
object SipAppUpdater {

    const val EXTRA_INSTALL_UPDATE = "org.sipdroid.sipua.EXTRA_INSTALL_UPDATE"

    private const val TAG = "SipAppUpdater"
    private const val REPO = "Sanjivns/sipdroid"
    private const val PREFS_NAME = "sipdroid_prefs"
    private const val KEY_AUTO_UPDATE = "auto_update_download"
    private const val KEY_LAST_CHECK_MS = "update_last_check_ms"
    private const val CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L
    private const val CHANNEL_UPDATES = "sipdroid_updates"
    private const val NOTIFICATION_ID = 4201
    private const val MIN_VALID_APK_BYTES = 100_000L

    enum class Status {
        IDLE,
        CHECKING,
        UP_TO_DATE,
        DOWNLOADING,
        READY,
        ERROR,
    }

    data class UpdateState(
        val status: Status,
        val latestTag: String = "",
        val releaseNotes: String = "",
        val progressPct: Int = 0,
        val apkFile: File? = null,
        val message: String = "",
    )

    interface Listener {
        fun onUpdateState(state: UpdateState)
    }

    private data class ReleaseInfo(
        val tag: String,
        val notes: String,
        val apkUrl: String,
        val expectedBytes: Long,
    )

    private val executor = Executors.newSingleThreadExecutor { Thread(it, "sip-updater") }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<Listener>()
    private val inFlight = AtomicBoolean(false)

    @Volatile
    private var state = UpdateState(Status.IDLE)

    @Volatile
    private var pendingInstallFile: File? = null

    @Volatile
    private var promptedTag: String = ""

    fun currentState(): UpdateState = state

    fun addListener(listener: Listener) {
        listeners.add(listener)
        listener.onUpdateState(state)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun autoDownloadEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_UPDATE, true)

    fun setAutoDownloadEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_UPDATE, enabled)
            .apply()
    }

    fun checkAndAutoDownload(context: Context, force: Boolean = false) {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!force) {
            if (!autoDownloadEnabled(appCtx)) return
            val elapsed = System.currentTimeMillis() - prefs.getLong(KEY_LAST_CHECK_MS, 0L)
            if (elapsed in 0 until CHECK_INTERVAL_MS) return
            if (SipCallController.currentCallState() != SipCallController.STATE_IDLE) return
        }
        if (!inFlight.compareAndSet(false, true)) return

        executor.execute {
            try {
                prefs.edit().putLong(KEY_LAST_CHECK_MS, System.currentTimeMillis()).apply()
                emit(UpdateState(Status.CHECKING, message = "Checking..."))

                val release = fetchLatestRelease()
                if (release == null) {
                    emit(UpdateState(Status.ERROR, message = "Could not check for updates"))
                    return@execute
                }

                if (!isNewerVersion(release.tag, BuildConfig.VERSION_NAME)) {
                    cleanupUpdatesDir(appCtx, keepFile = null)
                    emit(
                        UpdateState(
                            status = Status.UP_TO_DATE,
                            latestTag = release.tag,
                            releaseNotes = release.notes,
                            message = "Up to date",
                        ),
                    )
                    return@execute
                }

                val updatesDir = File(appCtx.cacheDir, "updates").apply { mkdirs() }
                val safeTag = release.tag.replace(Regex("[^A-Za-z0-9._-]"), "_")
                val target = File(updatesDir, "sipdroid-$safeTag.apk")

                if (target.exists() && isValidApk(appCtx, target)) {
                    cleanupUpdatesDir(appCtx, keepFile = target)
                    emit(
                        UpdateState(
                            status = Status.READY,
                            latestTag = release.tag,
                            releaseNotes = release.notes,
                            progressPct = 100,
                            apkFile = target,
                            message = "Tap to install ${release.tag}",
                        ),
                    )
                    postReadyNotification(appCtx, release.tag)
                    return@execute
                }

                if (!force && !autoDownloadEnabled(appCtx)) {
                    emit(
                        UpdateState(
                            status = Status.IDLE,
                            latestTag = release.tag,
                            releaseNotes = release.notes,
                            message = "Update ${release.tag} available",
                        ),
                    )
                    return@execute
                }

                downloadApk(appCtx, release, updatesDir, target)
            } catch (t: Throwable) {
                Log.w(TAG, "Update check/download failed", t)
                emit(UpdateState(Status.ERROR, message = "Update failed"))
            } finally {
                inFlight.set(false)
            }
        }
    }

    private fun downloadApk(
        appCtx: Context,
        release: ReleaseInfo,
        updatesDir: File,
        target: File,
    ) {
        val partFile = File(updatesDir, "${target.name}.part")
        partFile.delete()
        emit(
            UpdateState(
                status = Status.DOWNLOADING,
                latestTag = release.tag,
                releaseNotes = release.notes,
                progressPct = 0,
                message = "Downloading ${release.tag} (0%)",
            ),
        )

        var conn: HttpURLConnection? = null
        try {
            conn = openWithRedirects(release.apkUrl, accept = "application/octet-stream")
            if (conn.responseCode !in 200..299) {
                partFile.delete()
                emit(UpdateState(Status.ERROR, latestTag = release.tag, message = "Download failed (${conn.responseCode})"))
                return
            }

            val totalBytes = conn.contentLengthLong.takeIf { it > 0L } ?: release.expectedBytes
            var downloaded = 0L
            var lastPct = 0
            var lastEmitMs = System.currentTimeMillis()
            val buf = ByteArray(16 * 1024)

            conn.inputStream.use { input ->
                FileOutputStream(partFile).use { output ->
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                        downloaded += read
                        if (totalBytes > 0L) {
                            val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 99)
                            val now = System.currentTimeMillis()
                            if (pct - lastPct >= 2 || now - lastEmitMs >= 250L) {
                                lastPct = pct
                                lastEmitMs = now
                                emit(
                                    UpdateState(
                                        status = Status.DOWNLOADING,
                                        latestTag = release.tag,
                                        releaseNotes = release.notes,
                                        progressPct = pct,
                                        message = "Downloading ${release.tag} ($pct%)",
                                    ),
                                )
                            }
                        }
                    }
                    output.fd.sync()
                }
            }

            if (!isValidApk(appCtx, partFile)) {
                partFile.delete()
                emit(UpdateState(Status.ERROR, latestTag = release.tag, message = "Downloaded APK invalid"))
                return
            }

            cleanupUpdatesDir(appCtx, keepFile = partFile)
            if (target.exists()) target.delete()
            if (!partFile.renameTo(target)) {
                partFile.copyTo(target, overwrite = true)
                partFile.delete()
            }

            emit(
                UpdateState(
                    status = Status.READY,
                    latestTag = release.tag,
                    releaseNotes = release.notes,
                    progressPct = 100,
                    apkFile = target,
                    message = "Tap to install ${release.tag}",
                ),
            )
            postReadyNotification(appCtx, release.tag)
        } catch (t: Throwable) {
            Log.w(TAG, "APK download failed", t)
            partFile.delete()
            emit(UpdateState(Status.ERROR, latestTag = release.tag, message = "Update download failed"))
        } finally {
            conn?.disconnect()
        }
    }

    private fun fetchLatestRelease(): ReleaseInfo? {
        try {
            val conn = openWithRedirects(
                "https://api.github.com/repos/$REPO/releases/latest",
                accept = "application/vnd.github+json",
            )
            try {
                if (conn.responseCode == HttpURLConnection.HTTP_OK) {
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    val json = JSONObject(body)
                    val tag = json.optString("tag_name").trim()
                    val notes = json.optString("body").trim()
                    val assets = json.optJSONArray("assets")
                    var apkUrl = ""
                    var size = -1L
                    if (assets != null) {
                        for (i in 0 until assets.length()) {
                            val asset = assets.optJSONObject(i) ?: continue
                            val name = asset.optString("name")
                            if (name.endsWith(".apk", ignoreCase = true)) {
                                apkUrl = asset.optString("browser_download_url").trim()
                                size = asset.optLong("size", -1L)
                                break
                            }
                        }
                    }
                    if (tag.isNotEmpty()) {
                        val finalUrl = apkUrl.ifEmpty {
                            "https://github.com/$REPO/releases/download/$tag/app-release.apk"
                        }
                        return ReleaseInfo(tag, notes, finalUrl, size)
                    }
                }
            } finally {
                conn.disconnect()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "GitHub API lookup failed, falling back to redirect", t)
        }

        return try {
            val url = URL("https://github.com/$REPO/releases/latest")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 10_000
                readTimeout = 15_000
                setRequestProperty("User-Agent", "Sipdroid/${BuildConfig.VERSION_NAME}")
            }
            try {
                val code = conn.responseCode
                val location = conn.getHeaderField("Location").orEmpty()
                if (code in 300..399 && location.contains("/releases/tag/")) {
                    val tag = location.substringAfter("/releases/tag/").substringBefore('?').substringBefore('/').trim()
                    if (tag.isNotEmpty()) {
                        ReleaseInfo(
                            tag = tag,
                            notes = "",
                            apkUrl = "https://github.com/$REPO/releases/download/$tag/app-release.apk",
                            expectedBytes = -1L,
                        )
                    } else {
                        null
                    }
                } else {
                    null
                }
            } finally {
                conn.disconnect()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "GitHub redirect fallback failed", t)
            null
        }
    }

    private fun openWithRedirects(initialUrl: String, accept: String? = null): HttpURLConnection {
        var current = initialUrl
        for (hop in 0 until 6) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 10_000
                readTimeout = 20_000
                setRequestProperty("User-Agent", "Sipdroid/${BuildConfig.VERSION_NAME}")
                if (accept != null) {
                    setRequestProperty("Accept", accept)
                }
            }
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_MOVED_PERM ||
                code == HttpURLConnection.HTTP_MOVED_TEMP ||
                code == HttpURLConnection.HTTP_SEE_OTHER ||
                code == 307 ||
                code == 308
            ) {
                val location = conn.getHeaderField("Location").orEmpty()
                conn.disconnect()
                if (location.isEmpty()) break
                current = URL(URL(current), location).toString()
                continue
            }
            return conn
        }
        throw java.io.IOException("Too many redirects")
    }

    fun isNewerVersion(remoteTag: String, currentVersion: String): Boolean {
        val (rCore, rSuffix) = parseVersion(remoteTag)
        val (cCore, cSuffix) = parseVersion(currentVersion)
        if (rCore.isEmpty()) return false
        val len = maxOf(rCore.size, cCore.size)
        for (i in 0 until len) {
            val rPart = rCore.getOrElse(i) { 0 }
            val cPart = cCore.getOrElse(i) { 0 }
            if (rPart != cPart) return rPart > cPart
        }
        if (rSuffix == cSuffix) return false
        if (rSuffix.isEmpty()) return true
        if (cSuffix.isEmpty()) return false
        val rMatch = Regex("^(.*?)(\\d+)$").find(rSuffix)
        val cMatch = Regex("^(.*?)(\\d+)$").find(cSuffix)
        if (rMatch != null && cMatch != null && rMatch.groupValues[1] == cMatch.groupValues[1]) {
            val rNum = rMatch.groupValues[2].toIntOrNull() ?: 0
            val cNum = cMatch.groupValues[2].toIntOrNull() ?: 0
            if (rNum != cNum) return rNum > cNum
        }
        return rSuffix > cSuffix
    }

    private fun parseVersion(raw: String): Pair<List<Int>, String> {
        val clean = raw.trim().removePrefix("v").removePrefix("V")
        val dashIdx = clean.indexOf('-')
        val coreStr = if (dashIdx >= 0) clean.substring(0, dashIdx) else clean
        val suffix = if (dashIdx >= 0) clean.substring(dashIdx + 1).trim() else ""
        val core = coreStr.split('.')
            .mapNotNull { seg -> seg.filter { it.isDigit() }.toIntOrNull() }
        return core to suffix
    }

    private fun isValidApk(context: Context, file: File): Boolean {
        if (!file.exists() || file.length() < MIN_VALID_APK_BYTES) return false
        return try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageArchiveInfo(
                    file.path,
                    PackageManager.PackageInfoFlags.of(0),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageArchiveInfo(file.path, 0)
            }
            info?.packageName == context.packageName
        } catch (_: Throwable) {
            false
        }
    }

    private fun cleanupUpdatesDir(context: Context, keepFile: File?) {
        val dir = File(context.cacheDir, "updates")
        if (!dir.isDirectory) return
        val keepPath = keepFile?.absolutePath
        dir.listFiles()?.forEach { f ->
            if (f.absolutePath != keepPath) {
                f.delete()
            }
        }
    }

    private fun postReadyNotification(context: Context, tag: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_UPDATES,
                    "App Updates",
                    NotificationManager.IMPORTANCE_DEFAULT,
                ),
            )
        }
        val tapIntent = Intent(context, SipHomeActivity::class.java).apply {
            putExtra(EXTRA_INSTALL_UPDATE, true)
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(context, CHANNEL_UPDATES)
            .setSmallIcon(R.drawable.ic_vec_phone)
            .setContentTitle("Sipdroid $tag ready to install")
            .setContentText("Tap to install the downloaded update")
            .setContentIntent(pending)
            .setAutoCancel(true)
            .build()
        nm.notify(NOTIFICATION_ID, notification)
    }

    fun installApk(activity: Activity, apkFile: File) {
        if (!apkFile.exists()) {
            Toast.makeText(activity, "Update file missing, tap to re-download", Toast.LENGTH_SHORT).show()
            emit(UpdateState(Status.IDLE))
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !activity.packageManager.canRequestPackageInstalls()
        ) {
            pendingInstallFile = apkFile
            AlertDialog.Builder(activity)
                .setTitle("Allow app installs")
                .setMessage("Grant install permission for Sipdroid, then return to complete the update.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Open Settings") { _, _ ->
                    val intent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${activity.packageName}"),
                    )
                    activity.startActivity(intent)
                }
                .show()
            return
        }

        pendingInstallFile = null
        activity.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        val uri = SipUpdateProvider.uriFor(activity, apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        activity.startActivity(intent)
    }

    fun resumePendingInstall(activity: Activity) {
        val file = pendingInstallFile ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            activity.packageManager.canRequestPackageInstalls()
        ) {
            installApk(activity, file)
        }
    }

    fun showInstallPromptIfReady(activity: Activity) {
        val current = state
        val file = current.apkFile ?: return
        if (current.status != Status.READY || !file.exists()) return
        if (promptedTag == current.latestTag) return
        if (SipCallController.currentCallState() != SipCallController.STATE_IDLE) return
        if (activity.isFinishing || activity.isDestroyed) return

        promptedTag = current.latestTag
        AlertDialog.Builder(activity)
            .setTitle("Update ready (${current.latestTag})")
            .setMessage("Sipdroid ${current.latestTag} has finished downloading and is ready to install.")
            .setNegativeButton("Later", null)
            .setPositiveButton("Install now") { _, _ ->
                installApk(activity, file)
            }
            .show()
    }

    private fun emit(newState: UpdateState) {
        state = newState
        mainHandler.post {
            for (listener in listeners) {
                listener.onUpdateState(newState)
            }
        }
    }
}
