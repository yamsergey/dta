package io.yamsergey.dta.sidecar.ui.settings

import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.Toast
import io.yamsergey.dta.sidecar.SidecarSession
import io.yamsergey.dta.sidecar.settings.SidecarSettings
import io.yamsergey.dta.sidecar.ui.ComputerLine
import io.yamsergey.dta.sidecar.ui.Ui
import java.io.File

/**
 * Settings (feature 081, US7): the notification, masking of secrets in Share, and the line about what the computer adds. The
 * notification switch is applied by the app's own process (the bridge keeps it and the file); the sidecar never asks the system for
 * the permission to notify and says so when it is off there.
 */
class SettingsScreen(private val context: Context, private val session: SidecarSession) {
    private val ui = Ui(context)
    private val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(24)) }
    private val file = File(context.noBackupFilesDir, "dta/sidecar/settings.json")

    val view: View = ScrollView(context).apply { addView(column) }

    init { render() }

    private fun render() {
        column.removeAllViews()
        val settings = SidecarSettings.fresh(file)
        val systemOn = context.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() == true
        column.addView(toggle("Notification", if (systemOn) "Counts and the last request, with Capture screen. Removed when the app ends." else "Off for this app in the system settings, so no notification shows now; the switch is kept for when it is allowed there. DTA never asks for that permission.", settings.notificationOn) { on ->
            session.worker.execute {
                try {
                    // A closed app is never started by the sidecar: its process is asked only when it is there.
                    if (session.link.status.state == io.yamsergey.dta.sidecar.link.LinkState.NOT_RUNNING) throw IllegalStateException("not running")
                    context.contentResolver.call(Uri.parse("content://${context.packageName}.dta-sidecar-bridge"), "notification", null, android.os.Bundle().apply { putBoolean("on", on) })
                } catch (_: Exception) {
                    // The app is not running: the switch is kept in the file and applies when it starts.
                    SidecarSettings.fresh(file).notificationOn = on
                }
                session.runOnMain { render() }
            }
        })
        column.addView(toggle("Mask secrets in Share", if (settings.maskSecretsInShare) "Tokens, cookies and keys are masked in what you share." else "Secrets are shared as they were sent.", settings.maskSecretsInShare) { on ->
            session.settings.maskSecretsInShare = on
            render()
        })
        column.addView(ui.label("On your computer", 14f, ui.accent, bold = true).apply { setPadding(ui.dp(16), ui.dp(20), ui.dp(16), ui.dp(4)) })
        column.addView(ui.label("Also Timeline, the heap and your own scripts.", 13f, ui.text).apply { setPadding(ui.dp(16), 0, ui.dp(16), ui.dp(6)) })
        column.addView(link("Android Studio plugin", "https://plugins.jetbrains.com/plugin/31236") { open("https://plugins.jetbrains.com/plugin/31236") })
        column.addView(link(ComputerLine.CLI_INSTALL, "Tap to copy") { copy(ComputerLine.CLI_INSTALL) })
        column.addView(ui.label("Troubleshooting", 14f, ui.accent, bold = true).apply { setPadding(ui.dp(16), ui.dp(20), ui.dp(16), ui.dp(4)) })
        val crash = io.yamsergey.dta.sidecar.CrashLog.store(context).last()
        val first = crash?.text?.lineSequence()?.firstOrNull { it.contains("Exception") || it.contains("Error") }.orEmpty().take(90)
        column.addView(link("Last crash", if (crash == null) "None recorded" else "${io.yamsergey.dta.present.Clock.dateTime(crash.timeMs, java.util.TimeZone.getDefault())} · $first · tap to share") {
            if (crash != null) share(crash.text)
        })
    }

    /** The stack of the last crash, to whatever app the person picks (the sidecar's own process cannot be reached by adb on a phone). */
    private fun share(text: String) {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_SUBJECT, "DTA sidecar crash").putExtra(Intent.EXTRA_TEXT, text.take(100_000))
        try { context.startActivity(Intent.createChooser(send, "Share crash").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        catch (_: Exception) { copy(text) }
    }

    private fun toggle(title: String, sub: String, on: Boolean, change: (Boolean) -> Unit): View = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12))
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(ui.label(title, 16f, ui.text))
            addView(ui.label(sub, 14f, ui.muted))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = ui.dp(16) })
        addView(io.yamsergey.dta.sidecar.ui.kit.M3Switch(context, ui).apply {
            set(on)
            contentDescription = title
            onChange { checked -> if (checked != on) change(checked) }
        })
    }

    private fun link(text: String, sub: String, onClick: () -> Unit): View = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(8))
        minimumHeight = ui.dp(56)
        gravity = Gravity.CENTER_VERTICAL
        background = ui.pressable(0, 0)
        addView(ui.label(text, 16f, ui.accent, mono = text.startsWith("brew")))
        addView(ui.label(sub, 14f, ui.muted, lines = 1))
        setOnClickListener { onClick() }
    }

    private fun open(url: String) {
        try { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        catch (_: Exception) { Toast.makeText(context, "No app to open the link", Toast.LENGTH_SHORT).show() }
    }

    private fun copy(text: String) {
        (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("DTA", text))
        Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
    }
}
