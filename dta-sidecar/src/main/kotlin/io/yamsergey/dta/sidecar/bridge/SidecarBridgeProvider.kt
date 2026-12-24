package io.yamsergey.dta.sidecar.bridge

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri

/**
 * The bridge's entry in the app's own process (feature 081, bridge contract): the sidecar's interface reaches it with
 * `ContentResolver.call`. Not exported. The calls (capture, notification) arrive with their steps; until then it
 * answers nothing and holds nothing.
 */
class SidecarBridgeProvider : ContentProvider() {
    override fun onCreate(): Boolean {
        // Off the main thread: a binder call to the shortcut service has no place in the app's start.
        context?.applicationContext?.let { c -> Thread({ SidecarShortcuts.publish(c) }, "dta-sidecar-shortcuts").apply { isDaemon = true; start() } }
        return true
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
