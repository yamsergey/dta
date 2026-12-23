package io.yamsergey.dta.present.timeline

import io.yamsergey.dta.present.Units
import io.yamsergey.dta.protocol.timeline.SequenceStep
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * A step's label in parts, so the query can be coloured and cut last: [text] is their concatenation.
 * [fallbacks] are the shorter wordings of a response, tried in order when the whole one does not fit; the last
 * of them holds the query alone, which is cut in the middle only when no wording fits.
 */
data class Label(
    val prefix: String,
    val path: String,
    val query: String,
    val suffix: String,
    val fallbacks: List<Label> = emptyList(),
) {
    val text: String get() = prefix + path + query + suffix

    /**
     * This label cut to [room] (as [width] measures). A request: the path from the left first (`…/places`), then the
     * query's tail with `…`. A response: its [fallbacks] in order (duration, time, status go; what tells it apart stays
     * last), then the middle of its query.
     */
    fun fit(room: Int, width: (String) -> Int): Label {
        if (width(text) <= room) return this
        if (path.isEmpty() && (fallbacks.isNotEmpty() || query.isNotEmpty())) return fitResponse(room, width)
        var base = this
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
        if (query.length > 1) {
            // A request: the path went first; now the middle of the query, its head and tail stay.
            val q = query.drop(1)
            for (k in q.length - 1 downTo 2) {
                val head = (k + 1) / 2
                val cut = base.copy(query = "?" + q.take(head) + "…" + q.takeLast(k - head))
                if (width(cut.text) <= room) return cut
            }
        }
        val whole = base.text
        for (n in whole.length - 1 downTo 1) {
            val cut = Label(whole.take(n) + "…", "", "", "")
            if (width(cut.text) <= room) return cut
        }
        return Label("", "", "", "")
    }

    private fun fitResponse(room: Int, width: (String) -> Int): Label {
        val ladder = listOf(copy(fallbacks = emptyList())) + fallbacks
        ladder.firstOrNull { width(it.text) <= room }?.let { return it }
        val last = ladder.last()
        if (last.query.isNotEmpty()) {
            // The query goes last: its middle, then its first two characters and `…`.
            val q = last.query
            for (k in q.length - 1 downTo 3) {
                val head = (k + 1) / 2
                val cut = last.copy(query = q.take(head) + "…" + q.takeLast(k - head))
                if (width(cut.text) <= room) return cut
            }
            val cut = last.copy(query = q.take(2) + "…")
            if (width(cut.text) <= room) return cut
        }
        val whole = last.text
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
        val mark = if (step.linked) "⤷ " else ""
        val status = if (step.status != null && step.durationMs != null) "$mark${step.status}" else null
        val whole = if (differs) Label("$mark${step.label} · ", "", q!!, time + pencil + tail) else Label("$mark${step.label}", "", "", time + pencil + tail)
        // Too narrow for all of it: the duration goes first. What tells the reply apart stays last: its query when no other
        // request to the path has the same one (then the status and the time go first, the query is cut in the middle only
        // when nothing shorter is left), else its time, whole or absent (then the query goes before the status).
        val ladder = buildList {
            val st = status ?: return@buildList
            if (differs && !same) {
                add(Label("$st · ", "", q!!, time + pencil + tail))
                if (time.isNotEmpty()) add(Label("$st · ", "", q, pencil + tail))
                add(Label(mark, "", q, pencil + tail))
            } else {
                if (differs) add(Label("$st · ", "", q!!, time + pencil + tail))
                if (time.isNotEmpty()) {
                    add(Label(st + time, "", "", pencil + tail))
                    add(Label(time.removePrefix(" · "), "", "", pencil + tail))
                }
                add(Label(st, "", "", pencil + tail))
            }
        }
        return whole.copy(fallbacks = ladder)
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
