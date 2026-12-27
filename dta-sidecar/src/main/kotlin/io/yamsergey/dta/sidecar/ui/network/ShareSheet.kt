package io.yamsergey.dta.sidecar.ui.network

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import io.yamsergey.dta.present.Units
import io.yamsergey.dta.protocol.network.BodyInfo
import io.yamsergey.dta.protocol.network.BodyPart
import io.yamsergey.dta.sidecar.SidecarSession
import io.yamsergey.dta.sidecar.ui.Ui

/**
 * Share (feature 081, FR-013): cURL, the request and response as text, or the HAR of this run, through the system
 * share menu. Secrets are shared as they are unless the person turns masking on here; the HAR's size is stated. The work runs on the
 * session's worker; a failure is stated in the sheet.
 */
class ShareSheet(
    private val context: Context,
    private val session: SidecarSession,
    private val view: EntryView,
) {
    private val ui = Ui(context)
    private val share = ShareModel(session.network, session.settings, io.yamsergey.dta.sidekick.BuildConfig.BUILD, SidecarShareProvider.directory(context))
    private val dialog = io.yamsergey.dta.sidecar.ui.kit.SheetDialog(context)
    private val status = ui.label("", 12.5f, ui.muted)
    private var curlRow: LinearLayout? = null

    fun show() {
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(16))
            background = ui.rounded(ui.surface, 24)
            addView(ui.label("Share", 24f, ui.text).apply { setPadding(0, 0, 0, ui.dp(8)) })
            if (view.isMessage) addView(option("Message as text", "details and payload") { inBackground { shareMessage() } })
            if (!view.isSocket && !view.isMessage) {
                addView(option("cURL", share.curlPreview(view), share.curlLeftOut(view)) { inBackground { shareCurl() } }.also { curlRow = it })
                addView(option("Request and response as text", "headers and bodies") { inBackground { shareText() } })
            }
            addView(option("HAR of this run", ShareModel.harLine(null)) { inBackground { shareHar() } }.also(::sizeHar))
            addView(status.apply { setPadding(0, ui.dp(8), 0, ui.dp(4)) })
            addView(maskLine())
        }
        dialog.setContentView(column)
        val (of, what) = session to view
        dialog.again = { c -> ShareSheet(c, of, what).show() }
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
        }
        dialog.show()
    }

    /** [leftOut]: what [sub], one line, does not show; on its own line, so it is never cut off. */
    private fun option(title: String, sub: String, leftOut: String? = null, onClick: () -> Unit) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, ui.dp(12), 0, ui.dp(12))
        minimumHeight = ui.dp(56)
        background = ui.pressable(0, 0)
        addView(ui.label(title, 16f, ui.text))
        addView(ui.label(sub, 14f, ui.muted, lines = 1))
        leftOut?.let { addView(ui.label(it, 12f, ui.muted)) }
        setOnClickListener { onClick() }
    }

    /**
     * The HAR row's count and size, read off the main thread when the sheet opens and again while it is open: the export
     * writes the run as it is when tapped, so both figures follow it.
     */
    private fun sizeHar(row: LinearLayout) {
        session.worker.execute {
            val size = runCatching { share.harSize() }.getOrNull()
            session.runOnMain {
                if (!dialog.isShowing) return@runOnMain
                size?.let { (row.getChildAt(1) as TextView).text = ShareModel.harLine(it) }
                row.postDelayed({ if (dialog.isShowing) sizeHar(row) }, SIZE_EVERY_MS)
            }
        }
    }

    private fun maskLine(): TextView = ui.label("", 12f, ui.muted).apply {
        fun paint() {
            text = if (session.settings.maskSecretsInShare) "Tokens, cookies and keys are masked. Tap here to turn masking off." else "Masking is off: what you share has secrets as they were sent. Tap here to turn it on."
        }
        paint()
        isClickable = true
        setOnClickListener {
            session.settings.maskSecretsInShare = !session.settings.maskSecretsInShare
            paint()
            (curlRow?.getChildAt(1) as TextView?)?.text = share.curlPreview(view)
        }
    }

    // Not named `run`: inside a view's `apply { }` that would be the standard library's run, on the main thread.
    private fun inBackground(work: () -> Unit) {
        status.text = "Preparing…"
        session.worker.execute {
            try { work() } catch (e: Exception) { session.runOnMain { status.text = "Couldn't share: ${e.message ?: e.javaClass.simpleName}" } }
        }
    }

    private fun bodyText(part: BodyPart, info: BodyInfo?): String? {
        info ?: return null
        val model = BodyModel(session.network, view.entry.id, part, info)
        var content = model.read()
        var reads = 0
        while (content is BodyContent.Text && content.leftOut > 0 && reads++ < MAX_READS) content = model.readMore()
        return when (content) {
            is BodyContent.Text -> content.text + if (content.leftOut > 0) "\n[${content.leftOut} bytes left out]" else ""
            else -> null
        }
    }

    private fun shareMessage() {
        val payload = bodyText(BodyPart.MESSAGE, view.messageBody)
        val text = view.overview.joinToString("\n") { "${it.name}: ${it.value}" } + "\nConnection: ${view.connectionLabel ?: view.connectionId}" + (payload?.let { "\n\n$it" } ?: "")
        send(text, 0, "WebSocket message")
    }

    private fun shareCurl() {
        val e = view.entry as io.yamsergey.dta.protocol.network.HttpEntry
        val out = share.curl(view, bodyText(BodyPart.REQUEST, e.requestBody))
        send(out.text, out.masked, "cURL")
    }

    private fun shareText() {
        val e = view.entry as io.yamsergey.dta.protocol.network.HttpEntry
        val out = share.text(view, bodyText(BodyPart.REQUEST, e.requestBody), bodyText(BodyPart.RESPONSE, e.responseBody))
        send(out.text, out.masked, "Request and response")
    }

    /** On the worker: text too large for the intent is written to a file first. */
    private fun send(text: String, masked: Int, subject: String) {
        val file = OutgoingText.fileFor(SidecarShareProvider.directory(context), text)
        session.runOnMain {
            dialog.dismiss()
            val notes = listOfNotNull(
                masked.takeIf { it > 0 }?.let { "$it secret${if (it == 1) "" else "s"} masked" },
                file?.let { "shared as a file, ${Units.bytes(it.length())}" },
            )
            if (notes.isNotEmpty()) Toast.makeText(context, notes.joinToString(" · "), Toast.LENGTH_SHORT).show()
            val intent = Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_SUBJECT, subject) }
            if (file == null) intent.putExtra(Intent.EXTRA_TEXT, text) else attach(intent, file)
            val chooser = Intent.createChooser(intent, "Share").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (file != null) chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            context.startActivity(chooser)
        }
    }

    private fun attach(intent: Intent, file: java.io.File) {
        val uri = SidecarShareProvider.uriOf(context, file)
        intent.putExtra(Intent.EXTRA_STREAM, uri)
        intent.clipData = android.content.ClipData.newRawUri(file.name, uri)
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    private fun shareHar() {
        val har = share.har()
        session.runOnMain {
            dialog.dismiss()
            val note = buildString {
                append(har.summary)
                if (har.redacted) append(" · ${har.masked} secret${if (har.masked == 1) "" else "s"} masked") else append(" · not masked")
                if (har.bodiesOmitted > 0) append(" · ${har.bodiesOmitted} bod${if (har.bodiesOmitted == 1) "y" else "ies"} left out")
            }
            Toast.makeText(context, note, Toast.LENGTH_LONG).show()
            val uri = SidecarShareProvider.uriOf(context, har.file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "DTA run (HAR)")
                clipData = android.content.ClipData.newRawUri("HAR", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, "Share HAR").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }
    }

    companion object {
        private const val MAX_READS = 32
        private const val SIZE_EVERY_MS = 2_000L
    }
}
