package io.yamsergey.dta.sidecar.ui.rules

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.yamsergey.dta.sidecar.SidecarSession
import io.yamsergey.dta.sidecar.ui.Ui

/**
 * Add rule (feature 081, FR-030, FR-030a): what the rule applies to, what it does, the ready values or a custom one,
 * and for how long; "Turn on" installs it as a rule script. Platform views in a sheet at the bottom of the screen.
 */
class AddRuleSheet(
    private val context: Context,
    private val session: SidecarSession,
    private val rules: RulesModel,
    private val model: AddRuleModel,
    /** "GET /weather/places?q=osl" or "wss://…": what the rule was started from; null for a new rule. */
    private val from: String?,
    private val onDone: () -> Unit = {},
    restore: Kept? = null,
) {
    /** What a sheet built again (day and night, another window size) takes over. */
    class Kept(val model: AddRuleModel, val from: String?, val customOpen: Boolean, val problem: String, val typingIn: Field? = null, val keyboard: Boolean = false)

    /** The text field that had the focus. */
    enum class Field { ADDRESS, CUSTOM, BODY }

    private val ui = Ui(context)
    private val dialog = io.yamsergey.dta.sidecar.ui.kit.SheetDialog(context)
    private val column = LinearLayout(context)
    private val problem = ui.label(restore?.problem.orEmpty(), 12.5f, ui.error)
    /** The live state's note, apart from [problem], which is about what was entered. */
    private val away = ui.label("", 12.5f, ui.error)
    private var turnOnButton: TextView? = null
    private var customOpen = restore?.customOpen ?: false
    private val typingIn = restore?.typingIn
    private val keyboard = restore?.keyboard == true
    private var valueField: EditText? = null

    fun show() {
        column.orientation = LinearLayout.VERTICAL
        column.isFocusableInTouchMode = true
        column.setPadding(ui.dp(16), ui.dp(10), ui.dp(16), ui.dp(16))
        val sheet = ScrollView(context).apply {
            background = ui.rounded(ui.surface, 24)
            addView(column)
        }
        dialog.setContentView(sheet)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
            setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        render()
        showAway()
        dialog.show()
        when (typingIn) {
            Field.ADDRESS -> addressField
            Field.CUSTOM -> valueField
            Field.BODY -> bodyField
            null -> null
        }?.let { dialog.keyboardFor(it, keyboard) }
    }

    /** Null once the sheet is closed. An address typed and not yet taken is taken now. */
    fun keep(): Kept? {
        if (!dialog.isShowing) return null
        val typing = when { addressField?.hasFocus() == true -> Field.ADDRESS; valueField?.hasFocus() == true -> Field.CUSTOM; bodyField?.hasFocus() == true -> Field.BODY; else -> null }
        takeAddress()
        return Kept(model, from, customOpen, problem.text.toString(), typing, dialog.keyboardShown)
    }

    /** What is typed in the address field and not yet the model's. */
    private fun takeAddress() {
        val typed = addressField?.text?.toString()?.trim() ?: return
        if (typed != model.address.orEmpty()) model.address = typed
    }

    /** At once, for a screen that goes away: its window must not stay behind. */
    fun dismiss() = dialog.dismiss()

    /** The app's state changed (the link's, with or without a tap); on the main thread. */
    fun onStatus() {
        showAway()
    }

    /** Says that the app is paused or not running while it is, with "Turn on" off meanwhile; true when it is away. */
    private fun showAway(): Boolean {
        val note = rules.awayNote(session.link.status.state)
        away.text = note.orEmpty()
        away.visibility = if (note == null) ViewGroup.GONE else ViewGroup.VISIBLE
        turnOnButton?.apply {
            isEnabled = note == null
            alpha = if (note == null) 1f else 0.5f
        }
        return note != null
    }

    private fun label(text: String) = ui.label(text, 12f, ui.muted).apply { setPadding(0, ui.dp(12), 0, ui.dp(6)) }

    private fun render() {
        // The focus must not be in what is removed: the platform then searches a half removed tree and throws.
        addressField?.let { f -> f.onFocusChangeListener = null; takeAddress() }
        if (column.hasFocus()) column.requestFocus()
        column.removeAllViews()
        addressField = null
        val scopes = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val choices = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        column.addView(ui.label("Add rule", 24f, ui.text))
        from?.let { column.addView(ui.label(it, 14f, ui.muted, mono = true, lines = 1).apply { setPadding(0, ui.dp(2), 0, 0) }) }
        if (model.address == null || from == null) {
            column.addView(label("Address"))
            column.addView(EditText(context).apply {
                addressField = this
                hint = if (model.socket) "wss://host/path" else "https://host/path"
                setHintTextColor(ui.muted)
                setTextColor(ui.text)
                textSize = 14f
                isSingleLine = true
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                background = ui.rounded(ui.surface2, 8)
                setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(8))
                setText(model.address.orEmpty())
                // The scopes follow what is typed, so they are seen before "Turn on" without leaving the field.
                addTextChangedListener(object : android.text.TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    override fun afterTextChanged(s: android.text.Editable?) {
                        val socket = model.socket
                        takeAddress()
                        renderScopes(scopes)
                        // ws:// or wss:// typed (or no longer): the actions below are the other ones.
                        if (model.socket != socket) renderChoices(choices, scopes)
                        problem.text = ""
                        problem.visibility = ViewGroup.GONE
                    }
                })
                setOnFocusChangeListener { _, focused -> if (!focused) commitAddress(text.toString()) }
                // Enter does what "Turn on" does. The keyboard's own button comes as an editor action; a hardware Enter is taken
                // from the key, on whichever half of the press arrives ([EnterPresses]).
                setOnKeyListener { _, code, event ->
                    val isEnter = code == android.view.KeyEvent.KEYCODE_ENTER || code == android.view.KeyEvent.KEYCODE_NUMPAD_ENTER
                    if (isEnter && !event.isCanceled && enter.first(event.downTime)) enterTurnsOn()
                    isEnter
                }
                setOnEditorActionListener { _, _, _ -> enterTurnsOn(); true }
            }, ui.matchWidth())
        }
        column.addView(scopes, ui.matchWidth())
        renderScopes(scopes)
        column.addView(choices, ui.matchWidth())
        renderChoices(choices, scopes)
    }

    /** What the rule does and for how long, and "Turn on"; drawn by itself when the address turns into a socket's. */
    private var bodyField: EditText? = null

    private fun renderChoices(column: LinearLayout, scopes: LinearLayout) {
        if (column.hasFocus()) this.column.requestFocus()
        column.removeAllViews()
        bodyField = null
        valueField = null
        column.addView(label("Do"))
        column.addView(flow(model.actions.map { a -> ui.choice(a.label, a.kind == model.kind) { model.select(a.kind); customOpen = false; render() } }))
        val presets = model.presets()
        if (presets.isNotEmpty()) {
            column.addView(label(valueLabel()))
            val chips = presets.mapIndexed { i, p -> ui.choice(p.label, !customOpen && model.chosen == i) { customOpen = false; model.choose(i); render() } } +
                ui.choice("Custom…", customOpen) { customOpen = true; render() }
            column.addView(flow(chips))
            if (customOpen) column.addView(customField(), ui.matchWidth())
        }
        if (model.kind == AddRuleModel.Kind.ERROR) {
            column.addView(label("Body"))
            column.addView(EditText(context).apply {
                bodyField = this
                setText(model.body)
                setTextColor(ui.text)
                textSize = 12.5f
                typeface = android.graphics.Typeface.MONOSPACE
                background = ui.rounded(ui.surface2, 8)
                setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(8))
                addTextChangedListener(object : android.text.TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) { model.body = s?.toString().orEmpty() }
                    override fun afterTextChanged(s: android.text.Editable?) {}
                })
            }, ui.matchWidth())
        }
        column.addView(label("For"))
        column.addView(ui.segmented(model.durationLabels, if (model.duration == io.yamsergey.dta.present.core.rules.RuleDuration.NEXT_REQUEST) 0 else 1) {
            model.duration = if (it == 0) io.yamsergey.dta.present.core.rules.RuleDuration.NEXT_REQUEST else io.yamsergey.dta.present.core.rules.RuleDuration.UNTIL_OFF
            render()
        })
        // Drawn anew, it moves from where it was.
        (problem.parent as? ViewGroup)?.removeView(problem)
        column.addView(problem.apply { setPadding(0, ui.dp(8), 0, 0); visibility = if (text.isNullOrEmpty()) ViewGroup.GONE else ViewGroup.VISIBLE })
        (away.parent as? ViewGroup)?.removeView(away)
        column.addView(away.apply { setPadding(0, ui.dp(8), 0, 0) })
        column.addView(ui.button("Turn on", fill = true) { turnOn() }.also { turnOnButton = it }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ui.dp(14) })
        showAway()
        column.addView(ui.label("A rule is a DTA script: Android Studio's Script tab shows it too.", 12f, ui.muted).apply { setPadding(0, ui.dp(10), 0, 0) })
    }

    /** "Applies to", once there is an address; drawn by itself while the address is typed (the field stays). */
    private fun renderScopes(into: LinearLayout) {
        into.removeAllViews()
        if (!model.targetApplies || model.targets.isEmpty()) return
        into.addView(label("Applies to"))
        into.addView(ui.segmented(model.targets.map { it.label }, model.targetIndex) { model.targetIndex = it; render() })
        into.addView(ui.label(model.targets[model.targetIndex.coerceIn(0, model.targets.lastIndex)].summary, 14f, ui.muted, mono = true, lines = 2).apply { setPadding(0, ui.dp(6), 0, 0) })
    }

    private fun valueLabel() = when (model.kind) {
        AddRuleModel.Kind.DELAY -> "Delay"
        AddRuleModel.Kind.SLOW -> "Speed"
        AddRuleModel.Kind.ERROR -> "Status"
        AddRuleModel.Kind.FAIL -> "How"
        AddRuleModel.Kind.DELAY_MESSAGES -> "Delay each incoming message"
        AddRuleModel.Kind.PAUSE_STREAM -> "Hold back messages for"
        else -> ""
    }

    /** One per sheet: the field can be built anew between a press and its release. */
    private val enter = io.yamsergey.dta.sidecar.ui.kit.EnterPresses()

    private fun enterTurnsOn() {
        addressField?.let { commitAddress(it.text.toString()) }
        turnOn()
    }

    private fun commitAddress(text: String) {
        if (text.trim() == model.address) return
        model.address = text.trim()
        render()
    }

    private fun customField() = EditText(context).apply {
        valueField = this
        hint = when (model.kind) { AddRuleModel.Kind.SLOW -> "KB per second"; AddRuleModel.Kind.ERROR -> "Status, 100 to 599"; else -> "Seconds" }
        setHintTextColor(ui.muted)
        setTextColor(ui.text)
        textSize = 14f
        isSingleLine = true
        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        background = ui.rounded(ui.surface2, 8)
        setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(8))
        setText(model.customValue.orEmpty())
        setSelection(text.length)
        addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {
                model.custom(s?.toString().orEmpty())
                // A status being typed changes the body that was not typed.
                bodyField?.let { if (it.text.toString() != model.body) it.setText(model.body) }
            }
            override fun afterTextChanged(s: android.text.Editable?) {}
        })
        requestFocus()
    }

    /** Chips side by side, wrapping onto the next line. */
    private fun flow(chips: List<TextView>): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        var line = LinearLayout(context).also { it.orientation = LinearLayout.HORIZONTAL; addView(it) }
        var used = 0
        val width = (context.resources.displayMetrics.widthPixels - ui.dp(32))
        chips.forEach { chip ->
            chip.measure(android.view.View.MeasureSpec.UNSPECIFIED, android.view.View.MeasureSpec.UNSPECIFIED)
            val w = chip.measuredWidth + ui.dp(8)
            if (used + w > width && used > 0) {
                line = LinearLayout(context).also { it.orientation = LinearLayout.HORIZONTAL; addView(it, ui.matchWidth().apply { topMargin = ui.dp(8) }) }
                used = 0
            }
            line.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ui.chipHeight).apply { rightMargin = ui.dp(8) })
            used += w
        }
    }

    /** The address field while it is on screen: its text is read when the button is tapped (a button does not take focus from the field). */
    private var addressField: EditText? = null

    private fun turnOn() {
        if (showAway()) return
        if (addressField?.isAttachedToWindow == true) takeAddress()
        val rule = model.rule()
        if (rule == null) { problem.text = model.missing(); problem.visibility = ViewGroup.VISIBLE; return }
        problem.text = ""
        session.worker.execute {
            var degraded = emptyList<String>()
            val refused = rules.add(rule) { degraded = it }
            session.runOnMain {
                // The rule is on, but not everything it says: told as the sheet goes, for a rule added from an entry too.
                if (refused == null && degraded.isNotEmpty()) android.widget.Toast.makeText(context, degraded.joinToString("\n"), android.widget.Toast.LENGTH_LONG).show()
                // Refused because the app went away meanwhile: the live note says it, once.
                if (refused == null) { dialog.dismiss(); onDone() } else if (!(showAway() && refused == away.text.toString())) { problem.text = refused; problem.visibility = ViewGroup.VISIBLE }
            }
        }
    }
}
