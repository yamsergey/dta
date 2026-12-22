package io.yamsergey.dta.present.timeline

import io.yamsergey.dta.present.Units
import io.yamsergey.dta.protocol.timeline.SequenceStep
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * A step's label in parts, so the query can be coloured and cut last: [text] is their concatenation.
 * [brief] is the prefix without its milliseconds, tried first when the room is short; [fallbacks] are
 * the shorter wordings that still tell the row apart, tried when cutting this one is not enough.
 */
data class Label(
    val prefix: String,
    val path: String,
    val query: String,
    val suffix: String,
    val brief: String? = null,
    val fallbacks: List<Label> = emptyList(),
) {
    val text: String get() = prefix + path + query + suffix

    /**
     * This label cut to [room] (as [width] measures). A request: the path from the left first (`…/places`), then the
     * query's tail with `…`. A response: its milliseconds first, then the middle of its query; what tells it apart is kept.
     */
    fun fit(room: Int, width: (String) -> Int): Label {
        if (width(text) <= room) return this
        var base = this
        brief?.let { b ->
            val cut = copy(prefix = b, brief = null)
            if (width(cut.text) <= room) return cut
            base = cut
        }
        val segments = path.trim('/').split('/').filter { it.isNotEmpty() }
        if (path.startsWith("/") && segments.size > 1) {
            for (k in segments.size - 1 downTo 1) {
                val cut = base.copy(path = "…/" + segments.takeLast(k).joinToString("/"))
                if (width(cut.text) <= room) return cut
            }
            base = base.copy(path = "…/" + segments.last())
            if (width(base.text) > room) base = base.copy(path = "…")
        }
        if (path.startsWith("/") && width(base.text) > room && base.path != "…") base = base.copy(path = "…")
        if (width(base.text) <= room) return base
        if (path.isEmpty()) {
            // A response: the middle of the query goes, its start and end tell the queries apart.
            for (k in query.length - 1 downTo 2) {
                val head = (k + 1) / 2
                val cut = base.copy(query = query.take(head) + "…" + query.takeLast(k - head))
                if (width(cut.text) <= room) return cut
            }
        } else if (query.length > 1) {
            // A request: the path went first; now the middle of the query, its head and tail stay.
            val q = query.drop(1)
            for (k in q.length - 1 downTo 2) {
                val head = (k + 1) / 2
                val cut = base.copy(query = "?" + q.take(head) + "…" + q.takeLast(k - head))
                if (width(cut.text) <= room) return cut
            }
        }
        for (f in fallbacks) {
            val cut = f.fit(room, width)
            if (width(cut.text) <= room && !cut.text.endsWith("…")) return cut
        }
        val whole = base.text
        for (n in whole.length - 1 downTo 1) {
            val cut = Label(whole.take(n) + "…", "", "", "")
            if (width(cut.text) <= room) return cut
        }
        return Label("", "", "", "")
    }
}

/**
 * Feature 079 (B2): what the Sequence's rows say, the same for the plugin and the command line. A request reads
 * `METHOD path?query`; a response says which request it answers when the page holds several to the same path: by
 * the query when the queries differ, by the request's time when they are the same. ✎ says a script changed it.
 */
class SequenceLabels(private val steps: List<SequenceStep>, private val zone: ZoneId = ZoneId.systemDefault()) {
    private val answers = steps.filter { it.back && it.url != null && it.eventId != null }.groupBy { it.method to it.path }

    fun label(step: SequenceStep): Label {
        if (step.url == null || step.eventId == null) return Label(SequenceText.label(step), "", "", "")
        val marks = if (step.linked) "⤷ " else ""
        val judged = if (step.notJudged) SequenceText.NOT_JUDGED else ""
        if (!step.back) return Label(marks + "${step.method ?: "?"} ", step.path.orEmpty(), step.query?.let { "?$it" }.orEmpty(), judged)
        val others = answers[step.method to step.path].orEmpty().filter { it.entryId != step.entryId }
        val q = step.query
        val differs = q != null && others.any { it.query != q }
        val same = others.any { it.query == q }
        val time = if (same) step.atMs?.let { " · " + CLOCK.withZone(zone).format(Instant.ofEpochMilli(it)) }.orEmpty() else ""
        val pencil = if (step.script != null) " ✎" else ""
        val tail = judged
        val brief = if (step.status != null && step.durationMs != null) "${step.status}" else null
        fun head(withMs: Boolean) = (if (step.linked) "⤷ " else "") + (if (withMs) step.label else brief ?: step.label)
        val label = if (differs) Label(head(true) + " · ", "", q!!, time + pencil + tail, brief = brief?.let { head(false) + " · " })
        else Label(head(true), "", "", time + pencil + tail, brief = brief?.let { head(false) })
        // Too narrow for all of it: the time tells every response apart (whole or not at all), the query only those with another
        // query, the status alone is the last word.
        val alone = buildList {
            if (time.isNotEmpty()) {
                add(Label(head(false) + time, "", "", pencil + tail))
                add(Label(time.removePrefix(" · "), "", "", pencil + tail))
            }
            if (differs) add(Label(head(false) + " · ", "", q!!, pencil + tail))
            add(Label(head(false), "", "", pencil + tail))
        }
        return label.copy(fallbacks = alone)
    }

    /** The lines of a network step's hover: the full URL, status, time, size, what the script did; none for another step. */
    fun hover(step: SequenceStep): List<String> {
        val url = step.url ?: return emptyList()
        val at = if (step.back) step.atMs else step.wallMs
        return listOfNotNull(
            url,
            listOfNotNull(step.status?.toString(), step.durationMs?.let { "$it ms" }).joinToString(" · ").ifEmpty { null },
            at?.let { "at " + CLOCK.withZone(zone).format(Instant.ofEpochMilli(it)) },
            step.sizeBytes?.let(Units::bytes),
            step.script,
        )
    }

    private companion object {
        val CLOCK: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
    }
}
