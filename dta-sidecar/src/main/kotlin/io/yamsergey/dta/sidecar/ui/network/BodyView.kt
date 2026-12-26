package io.yamsergey.dta.sidecar.ui.network

import android.content.Context
import android.graphics.BitmapFactory
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import io.yamsergey.dta.protocol.network.BodyInfo
import io.yamsergey.dta.protocol.network.BodyPart
import io.yamsergey.dta.sidecar.SidecarSession
import io.yamsergey.dta.sidecar.ui.Ui
import io.yamsergey.dta.sidecar.ui.json.GraphText
import io.yamsergey.dta.sidecar.ui.json.JsonView
import io.yamsergey.dta.sidecar.ui.json.JsonViewModel

/**
 * One body on the screen: reads its first page off the main thread, shows what it is (text, image, protobuf by field
 * numbers, binary head, or why it is missing), states what is left out and offers to read on.
 */
class BodyView(
    private val context: Context,
    private val session: SidecarSession,
    id: String,
    part: BodyPart,
    private val info: BodyInfo,
    restore: Kept? = null,
) {
    /** What a body built again takes over: the pages read so far and what was open in the Tree and the Graph. */
    class Kept(val model: BodyModel, val content: BodyContent, val json: JsonViewModel.State?)

    private val ui = Ui(context)
    private val model = restore?.model ?: BodyModel(session.network, id, part, info)
    private var content: BodyContent? = null
    private var json: JsonViewModel? = null
    private var openBefore = restore?.json

    val view: LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = ui.rounded(ui.surface, 12)
        setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10))
        addView(ui.label("Reading…", 13f, ui.muted))
    }

    init {
        restore?.let { content = it.content; render(it.content) }
    }

    fun keep(): Kept? = content?.let { Kept(model, it, json?.state() ?: openBefore) }

    private fun json(text: String): View {
        val viewModel = JsonViewModel(text, session.settings, GraphText.measure())
        openBefore?.let(viewModel::restore)
        openBefore = null
        json = viewModel
        return JsonView(context, viewModel)
    }

    /** The text as far as it is read, for Copy; null when the body is not text. */
    fun text(): String? = when (val c = content) {
        is BodyContent.Text -> c.text
        is BodyContent.Protobuf -> c.json
        else -> null
    }

    fun load() {
        if (content == null) inBackground { model.read() }
    }

    // Not named `run`: inside a view's `apply { }` that would be the standard library's run, on the main thread.
    private fun inBackground(step: () -> BodyContent) {
        session.worker.execute {
            val c = step()
            session.runOnMain { content = c; render(c) }
        }
    }

    private fun render(c: BodyContent) {
        view.removeAllViews()
        when (c) {
            is BodyContent.Text -> {
                c.note?.let { view.addView(ui.label(it, 12f, ui.muted).apply { setPadding(0, 0, 0, ui.dp(6)) }) }
                if (c.json) view.addView(json(c.text))
                else view.addView(ui.label(c.text, 12.5f, ui.text, mono = true).apply { setTextIsSelectable(true) })
                more(c)
            }
            is BodyContent.Image -> {
                val bitmap = BitmapFactory.decodeByteArray(c.bytes, 0, c.bytes.size)
                if (bitmap == null) view.addView(ui.label("This ${c.mime} could not be drawn here (${c.bytes.size} bytes).", 13f, ui.muted))
                else view.addView(ImageView(context).apply { setImageBitmap(bitmap); adjustViewBounds = true }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
            is BodyContent.Protobuf -> {
                view.addView(ui.label(c.note, 12f, ui.muted).apply { setPadding(0, 0, 0, ui.dp(6)) })
                c.problem?.let { view.addView(ui.label("Reading stopped: $it", 12f, ui.warn).apply { setPadding(0, 0, 0, ui.dp(6)) }) }
                view.addView(json(c.json))
            }
            is BodyContent.Binary -> {
                c.note?.let { view.addView(ui.label(it, 12f, ui.muted).apply { setPadding(0, 0, 0, ui.dp(6)) }) }
                view.addView(ui.label(c.hex, 11.5f, ui.text, mono = true))
                if (c.total > BodyModel.HEX_HEAD) view.addView(ui.label("First ${BodyModel.HEX_HEAD} bytes shown.", 12f, ui.muted).apply { setPadding(0, ui.dp(6), 0, 0) })
            }
            is BodyContent.Missing -> view.addView(ui.label(c.reason, 13f, ui.warn))
        }
    }

    private fun more(c: BodyContent.Text) {
        val statement = c.statement ?: return
        view.addView(ui.label(statement, 12f, ui.muted).apply { setPadding(0, ui.dp(8), 0, ui.dp(6)) })
        view.addView(ui.button("Show more", tonal = true) { inBackground { model.readMore() } })
    }
}
