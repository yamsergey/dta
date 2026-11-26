package io.yamsergey.dta.studio.ui

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionToolbar
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.util.ui.JBUI
import javax.swing.Icon
import javax.swing.JComponent

/**
 * Feature 075 rule 1: an action of a tab's vertical icon strip. [label] is the tooltip (null hides it: an action
 * the shown content does not have); [enabled] greys it.
 */
class StripAction(
    private val icon: Icon,
    private val label: () -> String?,
    private val enabled: () -> Boolean = { true },
    private val run: () -> Unit,
) : DumbAwareAction() {
    constructor(text: String, icon: Icon, enabled: () -> Boolean = { true }, run: () -> Unit) : this(icon, { text }, enabled, run)

    init { templatePresentation.icon = icon }

    override fun getActionUpdateThread() = ActionUpdateThread.EDT
    override fun actionPerformed(e: AnActionEvent) = run()
    override fun update(e: AnActionEvent) {
        val text = label()
        e.presentation.isVisible = text != null
        e.presentation.text = text ?: ""
        e.presentation.description = text
        e.presentation.icon = icon
        e.presentation.isEnabled = enabled()
    }
}

/** A separator that shows only when [shown] (the strip of a tab changes with its content). */
class StripSeparator(private val shown: () -> Boolean = { true }) : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT
    override fun actionPerformed(e: AnActionEvent) = Unit
    override fun update(e: AnActionEvent) { e.presentation.isVisible = shown() }
}

/** The vertical strip at a list's left, as Network and the IDE's Logcat and Run views have it. */
fun actionStrip(place: String, target: JComponent, vararg actions: AnAction): ActionToolbar =
    ActionManager.getInstance().createActionToolbar(place, DefaultActionGroup(actions.toList()), false).apply {
        targetComponent = target
        component.isOpaque = false
        component.border = JBUI.Borders.emptyRight(2)
    }
