package io.yamsergey.dta.present.timeline

import io.yamsergey.dta.present.Units
import io.yamsergey.dta.protocol.timeline.SequenceStep
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** A step's label in parts, so the query can be coloured and cut last: [text] is their concatenation. */
data class Label(val prefix: String, val path: String, val query: String, val suffix: String) {
    val text: String get() = prefix + path + query + suffix

    /** This label cut to [room] (as [width] measures): the path from the left first (`…/places`), then the query's tail with `…`. */
    fun fit(room: Int, width: (String) -> Int): Label {
        if (width(text) <= room) return this
        var base = this
        val segments = path.trim('/').split('/').filter { it.isNotEmpty() }
        if (path.startsWith("/") && segments.size > 1) {
            for (k in segments.size - 1 downTo 1) {
                val cut = copy(path = "…/" + segments.takeLast(k).joinToString("/"))
                if (width(cut.text) <= room) return cut
            }
            base = copy(path = "…/" + segments.last())
        }
        for (n in query.length - 1 downTo 1) {
            val cut = base.copy(query = query.take(n) + "…")
            if (width(cut.text) <= room) return cut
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
        val marks = (if (step.linked) "⤷ " else "") + (if (step.script != null) "✎ " else "")
        val judged = if (step.notJudged) SequenceText.NOT_JUDGED else ""
        if (!step.back) return Label(marks + "${step.method ?: "?"} ", step.path.orEmpty(), step.query?.let { "?$it" }.orEmpty(), judged)
        val others = answers[step.method to step.path].orEmpty().filter { it.entryId != step.entryId }
        val q = step.query
        val differs = q != null && others.any { it.query != q }
        val same = q != null && others.any { it.query == q }
        val time = if (same) step.atMs?.let { " · " + CLOCK.withZone(zone).format(Instant.ofEpochMilli(it)) }.orEmpty() else ""
        return if (differs) Label("$marks${step.label} · ", "", q!!, time + judged) else Label(marks + step.label, "", "", time + judged)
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
