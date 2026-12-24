package io.yamsergey.dta.sidecar.bridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Notification actions land here, in the app's own process (feature 081); the actions arrive with the notification step. Not exported. */
class SidecarBridgeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = Unit
}
