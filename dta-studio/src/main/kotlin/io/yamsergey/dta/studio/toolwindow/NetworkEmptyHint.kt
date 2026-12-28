package io.yamsergey.dta.studio.toolwindow

/** The line under the Network list that speaks of an empty or loading list; empty when there is nothing to say (D-153). */
internal object NetworkEmptyHint {
    /** Puts the hint on the footer's label, with the whole words on hover for a width that ends them with an ellipsis (D-441). */
    fun show(label: javax.swing.JLabel, text: String) {
        label.text = text
        label.toolTipText = text.ifEmpty { null }
    }

    fun of(hasApp: Boolean, online: Boolean, loading: Boolean, rowsEmpty: Boolean, noSaved: Boolean, noFilter: Boolean, allKinds: Boolean, notRead: Boolean = false): String = when {
        !hasApp || !online -> ""
        loading && rowsEmpty -> "Loading…"
        // 081 (D-426): with the device not read, an empty list says nothing about what the app did.
        rowsEmpty && notRead && noSaved && noFilter && allKinds -> "Not running: its device history was not read. Start it, or read it with DTA on the device."
        rowsEmpty && notRead -> "No match here; the device history was not read. Start the app, or read it with DTA there."
        rowsEmpty && noSaved && noFilter && allKinds -> "No traffic yet. Requests appear here as the app makes them."
        rowsEmpty -> "Nothing matches these filters."
        else -> ""
    }
}
