package org.sipdroid.sipua

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Re-registers the saved SIP account after a reboot. */
class SipBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        // Keep the process alive just long enough to start registration; on
        // Android 14/15 an early return can get the process killed before the
        // foreground service comes up.
        val pendingResult = goAsync()
        val appContext = context.applicationContext
        Thread({
            try {
                SipCallController.initialize(appContext)
                SipCallController.register(appContext)
            } catch (error: Exception) {
                android.util.Log.w("SipBootReceiver", "boot re-register failed: ${error.message}")
            } finally {
                pendingResult.finish()
            }
        }, "sip-boot").start()
    }
}
