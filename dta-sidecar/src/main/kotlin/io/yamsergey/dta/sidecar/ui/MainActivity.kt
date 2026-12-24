package io.yamsergey.dta.sidecar.ui

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import io.yamsergey.dta.sidecar.R

/**
 * The sidecar's one activity (feature 081): a top bar, the section's content, and the bottom bar Network · Data ·
 * ViewModels · Layout. Platform views only. From [Frame.TWO_PANE_DP] wide the content is a list pane and a detail
 * pane side by side. The sections' screens come in later steps; each says so until then.
 */
class MainActivity : Activity() {
    private var section = Section.NETWORK
    private lateinit var content: FrameLayout
    private val tabs = LinkedHashMap<Section, LinearLayout>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        section = Section.of(savedInstanceState?.getString(STATE_SECTION)) ?: Section.of(intent?.getStringExtra(EXTRA_SCREEN)) ?: Section.NETWORK
        setContentView(build())
        show(section)
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        Section.of(intent.getStringExtra(EXTRA_SCREEN))?.let(::show)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_SECTION, section.screen)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        show(section)
    }

    private fun build(): View {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(color(R.color.dta_sidecar_background)) }
        root.addView(topBar(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(divider())
        content = FrameLayout(this)
        root.addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(divider())
        root.addView(bottomBar(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return root
    }

    private fun topBar(): View = TextView(this).apply {
        setText(R.string.dta_sidecar_title)
        textSize = 18f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(color(R.color.dta_sidecar_text))
        setBackgroundColor(color(R.color.dta_sidecar_bar))
        setPadding(dp(16), dp(14), dp(16), dp(14))
    }

    private fun bottomBar(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        setBackgroundColor(color(R.color.dta_sidecar_bar))
        Section.entries.forEach { s ->
            val tab = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(0, dp(8), 0, dp(8))
                isClickable = true
                contentDescription = getString(s.title)
                setOnClickListener { show(s) }
                addView(ImageView(context).apply { setImageResource(s.icon) }, LinearLayout.LayoutParams(dp(24), dp(24)))
                addView(TextView(context).apply { setText(s.title); textSize = 12f; gravity = Gravity.CENTER })
            }
            tabs[s] = tab
            addView(tab, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
    }

    private fun show(s: Section) {
        section = s
        tabs.forEach { (key, tab) ->
            val color = color(if (key == s) R.color.dta_sidecar_accent else R.color.dta_sidecar_text_muted)
            tab.getChildAt(0).let { (it as ImageView).setColorFilter(color) }
            (tab.getChildAt(1) as TextView).setTextColor(color)
            tab.isSelected = key == s
        }
        content.removeAllViews()
        val widthDp = (resources.displayMetrics.widthPixels / resources.displayMetrics.density).toInt()
        content.addView(if (Frame.twoPane(widthDp)) twoPane(s) else placeholder(s, getString(R.string.dta_sidecar_section_empty)))
    }

    private fun twoPane(s: Section): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        addView(placeholder(s, getString(R.string.dta_sidecar_section_empty)), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        addView(View(context).apply { setBackgroundColor(color(R.color.dta_sidecar_divider)) }, LinearLayout.LayoutParams(dp(1), ViewGroup.LayoutParams.MATCH_PARENT))
        addView(placeholder(s, ""), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.4f))
    }

    private fun placeholder(s: Section, text: String): View = TextView(this).apply {
        this.text = if (text.isEmpty()) "" else getString(s.title) + "\n" + text
        gravity = Gravity.CENTER
        setTextColor(color(R.color.dta_sidecar_text_muted))
    }

    private fun divider(): View = View(this).apply {
        setBackgroundColor(color(R.color.dta_sidecar_divider))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
    }

    private fun color(id: Int) = resources.getColor(id, theme)
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_SCREEN = "screen"
        private const val STATE_SECTION = "section"
    }
}
