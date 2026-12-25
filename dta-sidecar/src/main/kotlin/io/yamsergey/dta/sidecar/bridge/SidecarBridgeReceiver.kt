package io.yamsergey.dta.sidecar.bridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** The notification's "Capture screen" lands here, in the app's own process (feature 081). Not exported; any other action is ignored. */
class SidecarBridgeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != NotificationPoster.ACTION_CAPTURE) return
        val bridge = SidecarBridge.get() ?: return
        val pending = goAsync()
        bridge.captureFromNotification { pending.finish() }
    }
}
