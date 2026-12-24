package io.yamsergey.dta.sidecar.ui.network

import android.content.Context
import android.view.View
import android.widget.LinearLayout
import io.yamsergey.dta.sidecar.SidecarSession

/** The entry beside or over the list; filled in with its own step. */
class EntryScreen(private val context: Context, private val session: SidecarSession, private val item: NetworkListModel.Item, private val twoPane: Boolean, private val onClose: () -> Unit) {
    val view: View = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        val ui = io.yamsergey.dta.sidecar.ui.Ui(context)
        addView(ui.label(item.method + " " + item.path, 14f, ui.text, mono = true).apply { setPadding(ui.dp(16), ui.dp(16), ui.dp(16), ui.dp(16)) })
    }

    fun load() {}
}
