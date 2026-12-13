package io.yamsergey.dta.daemon.timeline

import io.yamsergey.dta.daemon.files.AnswerFile
import io.yamsergey.dta.present.timeline.TimelineEventText
import io.yamsergey.dta.protocol.answers.FileTarget
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.protocol.timeline.TimelineEvent
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 077 FR-019 (T017): the compact form of the timeline, one line per event: `HH:MM:SS.mmm  <source>  <kind>  <summary>  #<id>`.
 * The summary is the one-line text every surface uses; the full event is opened by its id.
 */
object TimelineCompact {
    private val TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
    private const val SUMMARY_MAX = 200

    fun lines(events: List<TimelineEvent>, zone: ZoneId = ZoneId.systemDefault()): List<String> = events.map { line(it, zone) }

    fun line(e: TimelineEvent, zone: ZoneId = ZoneId.systemDefault()): String {
        val time = TIME.format(Instant.ofEpochMilli(e.wallMs).atZone(zone))
        return "$time  ${e.source}  ${e.kind}  ${summary(e, zone)}  #${e.id}"
    }

    private fun summary(e: TimelineEvent, zone: ZoneId): String {
        val span = e.gap
        val text = if (span != null) {
            val clock = { ms: Long -> TIME.format(Instant.ofEpochMilli(ms).atZone(zone)).take(8) }
            "${span.cause} x${span.count} ${clock(span.from)}-${clock(span.to)}"
        } else {
            TimelineEventText.describe(e)
        }
        return text.replace(Regex("\\s*[\\r\\n]+\\s*"), " ").trim().let { if (it.length > SUMMARY_MAX) it.take(SUMMARY_MAX - 1) + "…" else it }
    }
}

/** 077 FR-006 (T017): the whole range of `timeline.events` written through the one answer-file writer. */
class TimelineOutput(private val files: AnswerFile) {
    /**
     * [events] to [path] (none: under the DTA home, `answers/`). Compact: the lines as text; otherwise JSON Lines, a header
     * line and one event per line. The target's item count is the number of events.
     */
    fun write(path: String?, events: List<TimelineEvent>, compact: Boolean, zone: ZoneId = ZoneId.systemDefault(), header: Map<String, String> = emptyMap()): FileTarget =
        if (compact) {
            files.write(path, OP, "txt", items = events.size) { out ->
                TimelineCompact.lines(events, zone).forEach { out.write((it + "\n").toByteArray(Charsets.UTF_8)) }
            }
        } else {
            val head = buildJsonObject {
                put("op", OP)
                header.forEach { (k, v) -> put(k, v) }
                put("events", events.size)
            }
            files.writeLines(path, OP, head, events.asSequence().map<TimelineEvent, JsonElement> { DtaJson.encodeToJsonElement(TimelineEvent.serializer(), it) })
        }

    /** D-214: the sequence's rows as JSON Lines; the header line names the op and carries what else the page says. */
    fun writeSequence(path: String?, page: io.yamsergey.dta.protocol.timeline.SequencePage, device: String?, app: String?, time: String = Instant.now().toString()): FileTarget {
        val rest = DtaJson.encodeToJsonElement(io.yamsergey.dta.protocol.timeline.SequencePage.serializer(), page.copy(steps = emptyList())) as kotlinx.serialization.json.JsonObject
        val head = buildJsonObject {
            put("op", SEQUENCE_OP); device?.let { put("device", it) }; app?.let { put("app", it) }; put("time", time)
            rest.forEach { (k, v) -> if (k !in setOf("op", "device", "app", "time")) put(k, v) }
        }
        return files.writeLines(path, SEQUENCE_OP, head, page.steps.asSequence().map { DtaJson.encodeToJsonElement(io.yamsergey.dta.protocol.timeline.SequenceStep.serializer(), it) })
    }

    private companion object {
        const val OP = "timeline.events"
        const val SEQUENCE_OP = "timeline.sequence"
    }
}
