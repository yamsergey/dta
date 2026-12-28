package io.yamsergey.dta.sidecar.ui.json

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import io.yamsergey.dta.sidecar.ui.Ui

/**
 * The line of a cut list in the Tree and above Formatted: "200 shown · 50 more · Show next 50", the action right after
 * the words. A long reason wraps within what the action leaves: neither is cut.
 */
internal class CutLine(context: Context, ui: Ui, private val onReadMore: (Any) -> Unit) : LinearLayout(context) {
    private val text = ui.label("", 13f, ui.muted)
    private var moreId: Any? = null
    private val action = ui.textButton("") { moreId?.let(onReadMore) }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(text, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(action, LayoutParams(LayoutParams.WRAP_CONTENT, ui.dp(40)))
    }

    fun bind(more: JsonViewModel.More, words: String = more.before) {
        moreId = more.id
        text.text = words
        action.visibility = if (more.action == null) View.GONE else View.VISIBLE
        action.text = more.action.orEmpty()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        if (width > 0) {
            val unspecified = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            if (action.visibility != View.GONE) action.measure(unspecified, unspecified)
            val taken = if (action.visibility == View.GONE) 0 else action.measuredWidth
            text.maxWidth = (width - paddingLeft - paddingRight - taken).coerceAtLeast(0)
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
