package org.sipdroid.sipua

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Re-registers the saved SIP account after a reboot. */
class SipBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        SipCallController.initialize(context)
        SipCallController.register(context)
    }
}
