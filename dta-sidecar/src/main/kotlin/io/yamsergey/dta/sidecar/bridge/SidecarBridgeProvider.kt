package io.yamsergey.dta.sidecar.bridge

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.app.Application

/**
 * The bridge's entry in the app's own process (feature 081, bridge contract): the sidecar's interface reaches it with
 * `ContentResolver.call`. Not exported. Calls: captureWhenShown, captureNow, notification.
 */
class SidecarBridgeProvider : ContentProvider() {
    override fun onCreate(): Boolean {
        (context?.applicationContext as? Application)?.let { SidecarBridge.install(it) }
        // Off the main thread: a binder call to the shortcut service has no place in the app's start.
        context?.applicationContext?.let { c -> Thread({ SidecarShortcuts.publish(c) }, "dta-sidecar-shortcuts").apply { isDaemon = true; start() } }
        return true
    }
    /** The sidecar's calls (bridge contract): `captureWhenShown`, `captureNow` and `notification`; anything else is refused by name. */
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val bridge = SidecarBridge.get() ?: return Bundle().apply { putString("error", "The bridge is not running in this process") }
        return when (method) {
            "captureWhenShown" -> Bundle().apply { putBoolean("pending", bridge.coordinator.captureWhenShown()) }
            "captureNow" -> bridge.coordinator.captureNow().let { r -> Bundle().apply { r.id?.let { putString("captureId", it) }; r.error?.let { putString("error", it) } } }
            "notification" -> {
                val on = extras?.getBoolean("on", true) ?: true
                bridge.setNotification(on)
                Bundle().apply { putBoolean("on", on) }
            }
            else -> Bundle().apply { putString("error", "Unknown bridge call: $method") }
        }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
