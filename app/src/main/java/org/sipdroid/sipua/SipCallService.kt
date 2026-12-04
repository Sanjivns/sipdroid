package org.sipdroid.sipua

import android.Manifest
import android.app.ActivityManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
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
import android.util.Log

/**
 * One foreground service for the whole account lifetime.
 *
 * While idle and registered it shows a minimal, silent `Status` notification;
 * during a call it switches to the high-importance `Call` notification with a
 * full-screen intent for incoming calls.
 */
class SipCallService : Service() {

    companion object {
        private const val TAG = "SipCallService"
        const val CHANNEL_STATUS = "sip_status"
        const val CHANNEL_INCOMING = "sip_incoming_call"
        const val CHANNEL_ONGOING = "sip_ongoing_call"
        const val CHANNEL_MISSED = "sip_missed_calls"

        /** Consumed by [SipHomeActivity] to pre-fill and place a callback. */
        const val ACTION_CALLBACK = "org.sipdroid.sipua.action.CALLBACK"
        const val EXTRA_NUMBER = "callback_number"

        private const val ACTION_STATUS = "org.sipdroid.sipua.action.STATUS"
        private const val ACTION_CALL = "org.sipdroid.sipua.action.CALL"
        private const val ACTION_ANSWER = "org.sipdroid.sipua.action.ANSWER"
        private const val ACTION_HANGUP = "org.sipdroid.sipua.action.HANGUP"
        private const val EXTRA_CALLER = "caller"
        private const val EXTRA_INCOMING = "incoming"

        private const val NOTIFICATION_STATUS = 1
        private const val NOTIFICATION_CALL = 2
        private const val NOTIFICATION_MISSED = 3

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

        /**
         * Posts a "Missed call" notification with a Call back action. Runs
         * independently of the foreground service so it survives the service
         * being stopped when the call ends.
         */
        @Suppress("DEPRECATION")
        fun notifyMissedCall(context: Context, caller: String, number: String) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                manager.createNotificationChannel(missedChannel(context))
            }
            val display = caller.ifBlank {
                number.ifBlank { context.getString(R.string.app_name) }
            }
            val builder = builder(context, CHANNEL_MISSED)
                .setSmallIcon(R.drawable.stat_sys_phone_call)
                .setContentTitle("Missed call")
                .setContentText(display)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_MISSED_CALL)
                .setContentIntent(openHome(context))
            if (number.isNotBlank()) {
                builder.addAction(0, "Call back", callbackIntent(context, number))
            }
            manager.notify(NOTIFICATION_MISSED, builder.build())
        }

        private fun callbackIntent(context: Context, number: String): PendingIntent {
            val intent = Intent(context, SipHomeActivity::class.java)
                .setAction(ACTION_CALLBACK)
                .putExtra(EXTRA_NUMBER, number)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            return PendingIntent.getActivity(
                context,
                ACTION_CALLBACK.hashCode(),
                intent,
                pendingFlags(),
            )
        }

        private fun missedChannel(context: Context): NotificationChannel =
            NotificationChannel(
                CHANNEL_MISSED,
                "Missed calls",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "Missed incoming calls"
                setShowBadge(true)
            }

        private fun builder(context: Context, channel: String): Notification.Builder =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(context, channel)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(context)
            }

        private fun openHome(context: Context): PendingIntent {
            val intent = Intent(context, SipHomeActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            return PendingIntent.getActivity(context, 0, intent, pendingFlags())
        }

        private fun openInCall(context: Context): PendingIntent {
            val intent = Intent(context, SipInCallActivity::class.java)
                .setAction("org.sipdroid.sipua.action.INCOMING_CALL")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return PendingIntent.getActivity(context, 1, intent, pendingFlags())
        }

        private fun serviceIntent(context: Context, action: String): PendingIntent {
            val intent = Intent(context, SipCallService::class.java).setAction(action)
            return PendingIntent.getService(context, action.hashCode(), intent, pendingFlags())
        }

        private fun pendingFlags(): Int =
            PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    PendingIntent.FLAG_IMMUTABLE
                } else {
                    0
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
        SipCallController.onServiceDestroyed()
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = getSystemService(NotificationManager::class.java)
        Log.i(TAG, "onStartCommand action=${intent?.action}")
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
                // Ringing and active calls both need the CPU awake; the
                // microphone FGS type stays reserved for answered calls.
                acquireCallWakeLock()
                manager?.cancel(NOTIFICATION_STATUS)
                // Drop any previous (insistent) call notification before it is
                // replaced, so the ringtone stops instantly on answer/decline.
                manager?.cancel(NOTIFICATION_CALL)
                val caller = intent.getStringExtra(EXTRA_CALLER).orEmpty()
                val incoming = intent.getBooleanExtra(EXTRA_INCOMING, false)
                Log.i(TAG, "incoming=$incoming callerPresent=${caller.isNotBlank()}")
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
                if (incoming) {
                    showIncomingCallUi()
                }
            }
            ACTION_ANSWER -> {
                SipCallController.answer()
                val showInCall = Intent(this, SipInCallActivity::class.java)
                    .setAction("org.sipdroid.sipua.action.INCOMING_CALL")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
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

    /**
     * Brings the in-call UI forward for an incoming call when the process is
     * visible, or over the lock screen when full-screen intents are allowed.
     * The CallStyle notification remains the fallback when neither holds.
     */
    private fun showIncomingCallUi() {
        val notificationsEnabled =
            getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() == true
        Log.i(TAG, "areNotificationsEnabled=$notificationsEnabled")
        val foreground = isProcessForeground()
        val locked = getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
        if (!foreground && !(locked && canUseFullScreenIntent())) return
        try {
            startActivity(
                Intent(this, SipInCallActivity::class.java)
                    .setAction("org.sipdroid.sipua.action.INCOMING_CALL")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
            Log.i(TAG, "launched SipInCallActivity foreground=$foreground locked=$locked")
        } catch (error: Exception) {
            Log.w(TAG, "incoming call UI launch failed: ${error.message}")
        }
    }

    private fun isProcessForeground(): Boolean {
        val manager = getSystemService(ActivityManager::class.java) ?: return false
        val pid = android.os.Process.myPid()
        return manager.runningAppProcesses?.any {
            it.pid == pid &&
                it.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        } == true
    }

    private fun canUseFullScreenIntent(): Boolean {
        val allowed = Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
            getSystemService(NotificationManager::class.java)?.canUseFullScreenIntent() == true
        Log.i(TAG, "canUseFullScreenIntent=$allowed")
        return allowed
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
            } catch (error: SecurityException) {
                Log.w(TAG, "startForeground with microphone type failed: ${error.message}")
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
        manager.createNotificationChannel(missedChannel(this))
    }

    private fun statusNotification(): Notification {
        val builder = builder(this, CHANNEL_STATUS)
            .setSmallIcon(R.drawable.stat_sys_phone_call)
            .setContentTitle(getString(R.string.app_name))
            .setContentText("Registered")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(openHome(this))
        return builder.build()
    }

    private fun callNotification(caller: String, incoming: Boolean): Notification {
        val displayCaller = caller.ifEmpty { getString(R.string.app_name) }
        val builder = builder(this, if (incoming) CHANNEL_INCOMING else CHANNEL_ONGOING)
            .setSmallIcon(R.drawable.stat_sys_phone_call)
            .setOngoing(true)
            .setOnlyAlertOnce(!incoming)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(openInCall(this))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val person = Person.Builder().setName(displayCaller).setImportant(true).build()
            val style = if (incoming) {
                Notification.CallStyle.forIncomingCall(
                    person,
                    serviceIntent(this, ACTION_HANGUP),
                    serviceIntent(this, ACTION_ANSWER),
                )
            } else {
                Notification.CallStyle.forOngoingCall(
                    person,
                    serviceIntent(this, ACTION_HANGUP),
                )
            }
            builder.setStyle(style).setCategory(Notification.CATEGORY_CALL)
            if (incoming) {
                builder.setFullScreenIntent(openInCall(this), true)
            } else {
                builder.setUsesChronometer(true)
                builder.setWhen(System.currentTimeMillis())
            }
        } else {
            builder
                .setContentTitle(if (incoming) "Incoming call" else "Call in progress")
                .setContentText(displayCaller)
                .setCategory(Notification.CATEGORY_CALL)
            if (incoming) {
                @Suppress("DEPRECATION")
                builder.setPriority(Notification.PRIORITY_HIGH)
                builder.setFullScreenIntent(openInCall(this), true)
                @Suppress("DEPRECATION")
                builder.addAction(0, "Answer", serviceIntent(this, ACTION_ANSWER))
                @Suppress("DEPRECATION")
                builder.addAction(0, "Decline", serviceIntent(this, ACTION_HANGUP))
            } else {
                @Suppress("DEPRECATION")
                builder.addAction(0, "Hang up", serviceIntent(this, ACTION_HANGUP))
            }
        }
        return builder.build()
    }

    private fun ringtoneAttributes(): AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    private fun defaultRingtoneUri() =
        RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
}
