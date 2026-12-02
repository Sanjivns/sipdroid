package org.sipdroid.sipua

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/**
 * One foreground service for the whole account lifetime.
 *
 * While idle and registered it shows a minimal, silent `Status` notification;
 * during a call it switches to the high-importance `Call` notification with a
 * full-screen intent for incoming calls.
 */
class SipCallService : Service() {

    companion object {
        const val CHANNEL_STATUS = "sip_status"
        const val CHANNEL_INCOMING = "sip_incoming_call"
        const val CHANNEL_ONGOING = "sip_ongoing_call"

        private const val ACTION_STATUS = "org.sipdroid.sipua.action.STATUS"
        private const val ACTION_CALL = "org.sipdroid.sipua.action.CALL"
        private const val ACTION_ANSWER = "org.sipdroid.sipua.action.ANSWER"
        private const val ACTION_HANGUP = "org.sipdroid.sipua.action.HANGUP"
        private const val EXTRA_CALLER = "caller"
        private const val EXTRA_INCOMING = "incoming"

        private const val NOTIFICATION_STATUS = 1
        private const val NOTIFICATION_CALL = 2

        fun startStatus(context: Context) {
            start(context, Intent(context, SipCallService::class.java).setAction(ACTION_STATUS))
        }

        fun startCall(context: Context, caller: String, incoming: Boolean) {
            val intent = Intent(context, SipCallService::class.java)
                .setAction(ACTION_CALL)
                .putExtra(EXTRA_CALLER, caller)
                .putExtra(EXTRA_INCOMING, incoming)
            start(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, SipCallService::class.java))
        }

        private fun start(context: Context, intent: Intent) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (error: IllegalStateException) {
                // Includes ForegroundServiceStartNotAllowedException on API
                // 31+ (e.g. a background boot re-register): log and carry on
                // rather than crashing the process.
                android.util.Log.w("SipCallService", "foreground start blocked: ${error.message}")
            }
        }
    }

    private var cpuWakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannels()
    }

    override fun onDestroy() {
        releaseCallWakeLock()
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = getSystemService(NotificationManager::class.java)
        when (intent?.action) {
            ACTION_STATUS -> {
                releaseCallWakeLock()
                manager?.cancel(NOTIFICATION_CALL)
                startForegroundCompat(
                    NOTIFICATION_STATUS,
                    statusNotification(),
                    includeMicrophone = false,
                )
            }
            ACTION_CALL -> {
                acquireCallWakeLock()
                manager?.cancel(NOTIFICATION_STATUS)
                val caller = intent.getStringExtra(EXTRA_CALLER).orEmpty()
                val incoming = intent.getBooleanExtra(EXTRA_INCOMING, false)
                val notification = callNotification(caller, incoming)
                if (incoming) {
                    // Keep the ringtone looping until answered, declined or
                    // timed out; the ongoing/status notification replaces it.
                    notification.flags = notification.flags or Notification.FLAG_INSISTENT
                }
                startForegroundCompat(
                    NOTIFICATION_CALL,
                    notification,
                    includeMicrophone = !incoming,
                )
            }
            ACTION_ANSWER -> {
                SipCallController.answer()
                val showInCall = Intent(this, SipInCallActivity::class.java)
                    .setAction("org.sipdroid.sipua.action.INCOMING_CALL")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(showInCall)
            }
            ACTION_HANGUP -> SipCallController.hangup()
            else -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private fun acquireCallWakeLock() {
        val lock = cpuWakeLock ?: (getSystemService(Context.POWER_SERVICE) as? PowerManager)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "sipdroid:call_cpu")
            ?.apply { setReferenceCounted(false) }
            ?.also { cpuWakeLock = it }
            ?: return
        if (!lock.isHeld) {
            try {
                lock.acquire(4 * 60 * 60 * 1000L)
            } catch (_: Exception) {
            }
        }
    }

    private fun releaseCallWakeLock() {
        val lock = cpuWakeLock ?: return
        if (lock.isHeld) {
            try {
                lock.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun startForegroundCompat(
        id: Int,
        notification: Notification,
        includeMicrophone: Boolean,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            includeMicrophone &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        ) {
            try {
                startForeground(
                    id,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                )
                return
            } catch (_: SecurityException) {
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(id, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL)
        } else {
            startForeground(id, notification)
        }
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val status = NotificationChannel(
            CHANNEL_STATUS,
            getString(R.string.app_name),
            NotificationManager.IMPORTANCE_MIN,
        ).apply {
            description = "Silent background status"
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }
        val incoming = NotificationChannel(
            CHANNEL_INCOMING,
            "Incoming calls",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "Alerts for incoming calls"
            setShowBadge(true)
            enableVibration(true)
            setSound(defaultRingtoneUri(), ringtoneAttributes())
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        val ongoing = NotificationChannel(
            CHANNEL_ONGOING,
            "Ongoing calls",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Silent ongoing call notification"
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannel(status)
        manager.createNotificationChannel(incoming)
        manager.createNotificationChannel(ongoing)
    }

    private fun statusNotification(): Notification {
        val builder = builder(CHANNEL_STATUS)
            .setSmallIcon(R.drawable.stat_sys_phone_call)
            .setContentTitle(getString(R.string.app_name))
            .setContentText("Registered")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(openHome())
        return builder.build()
    }

    private fun callNotification(caller: String, incoming: Boolean): Notification {
        val builder = builder(if (incoming) CHANNEL_INCOMING else CHANNEL_ONGOING)
            .setSmallIcon(R.drawable.stat_sys_phone_call)
            .setContentTitle(if (incoming) "Incoming call" else "Call in progress")
            .setContentText(caller.ifEmpty { getString(R.string.app_name) })
            .setOngoing(true)
            .setOnlyAlertOnce(!incoming)
            .setCategory(Notification.CATEGORY_CALL)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(openInCall())
        if (incoming) {
            @Suppress("DEPRECATION")
            builder.setPriority(Notification.PRIORITY_HIGH)
            builder.setFullScreenIntent(openInCall(), true)
            @Suppress("DEPRECATION")
            builder.addAction(0, "Answer", serviceIntent(ACTION_ANSWER))
            @Suppress("DEPRECATION")
            builder.addAction(0, "Decline", serviceIntent(ACTION_HANGUP))
        } else {
            @Suppress("DEPRECATION")
            builder.addAction(0, "Hang up", serviceIntent(ACTION_HANGUP))
        }
        return builder.build()
    }

    private fun builder(channel: String): Notification.Builder =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channel)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

    private fun openHome(): PendingIntent {
        val intent = Intent(this, SipHomeActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(this, 0, intent, pendingFlags())
    }

    private fun openInCall(): PendingIntent {
        val intent = Intent(this, SipInCallActivity::class.java)
            .setAction("org.sipdroid.sipua.action.INCOMING_CALL")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(this, 1, intent, pendingFlags())
    }

    private fun serviceIntent(action: String): PendingIntent {
        val intent = Intent(this, SipCallService::class.java).setAction(action)
        return PendingIntent.getService(this, action.hashCode(), intent, pendingFlags())
    }

    private fun pendingFlags(): Int =
        PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0

    private fun ringtoneAttributes(): AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    private fun defaultRingtoneUri() =
        RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
}
