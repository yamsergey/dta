package io.yamsergey.dta.studio.toolwindow

/** The line under the Network list that speaks of an empty or loading list; empty when there is nothing to say (D-153). */
internal object NetworkEmptyHint {
    fun of(hasApp: Boolean, online: Boolean, loading: Boolean, rowsEmpty: Boolean, noSaved: Boolean, noFilter: Boolean, allKinds: Boolean, notRead: Boolean = false): String = when {
        !hasApp || !online -> ""
        loading && rowsEmpty -> "Loading…"
        // 081 (D-426): with the device not read, an empty list says nothing about what the app did.
        rowsEmpty && notRead && noSaved && noFilter && allKinds -> "The app is not running: what it recorded on the device was not read. Start it, or read it with DTA on the device."
        rowsEmpty && notRead -> "Nothing on this computer matches; what the app recorded on the device was not read. Start it, or read it with DTA on the device."
        rowsEmpty && noSaved && noFilter && allKinds -> "No traffic yet. Requests appear here as the app makes them."
        rowsEmpty -> "Nothing matches these filters."
        else -> ""
    }
}
