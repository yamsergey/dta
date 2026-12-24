package io.yamsergey.dta.daemon.timeline

import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.InterventionRecord
import io.yamsergey.dta.protocol.network.MaskedLocation
import io.yamsergey.dta.protocol.network.NetworkEntry
import io.yamsergey.dta.protocol.network.Redactor
import io.yamsergey.dta.protocol.timeline.SequencePage
import io.yamsergey.dta.protocol.timeline.SequenceStep

/**
 * Feature 079 (B1): the timeline keeps no query values, so the sequence joins each network step with its
 * Network entry by id, in one batched read for the steps on the page, and tells the pieces to every client:
 * method, path, query, URL, status, time, size and what the script did. For agents the entry goes through the
 * same redactor Network uses, so a query value is masked here as it is there (072). An entry no longer kept
 * leaves its steps as they were.
 */
object SequenceJoin {
    /** [page] with its steps joined; [masked]: what the redactor masked, for the page's redaction note. */
    class Joined(val page: SequencePage, val masked: List<MaskedLocation>)

    /** The one sentence of the note (048, from 079); [reason] is the read's error, or `no longer kept` for entries the copy does not hold. */
    private fun note(reason: String) = "requests show without their queries, status and script: their Network entries could not be read ($reason)"

    /** The network steps of [page] (events with an entry), by entry id. */
    fun ids(page: SequencePage): Set<String> = page.steps.filter { it.eventId != null && it.entryId != null }.mapTo(LinkedHashSet()) { it.entryId!! }

    suspend fun join(page: SequencePage, redact: Boolean, read: suspend (Set<String>) -> Map<String, NetworkEntry>): Joined {
        val ids = ids(page)
        if (ids.isEmpty()) return Joined(page, emptyList())
        val found = try { read(ids) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
            return Joined(page.copy(queriesNote = note(e.message ?: e.javaClass.simpleName)), emptyList())
        }
        val masked = ArrayList<MaskedLocation>()
        val entries = HashMap<String, HttpEntry>()
        for ((id, entry) in found) {
            if (entry !is HttpEntry) continue
            if (redact) Redactor.entry(entry).let { (e, info) -> masked += info.masked; entries[id] = e as HttpEntry } else entries[id] = entry
        }
        val steps = page.steps.map { step ->
            val entry = step.takeIf { it.eventId != null }?.entryId?.let(entries::get) ?: return@map step
            piece(step, entry)
        }
        // Not silent (constitution III): a request whose entry the copy no longer holds reads without its query, and the page says so.
        val missing = ids.count { it !in entries }
        val note = if (missing == 0) null else note("no longer kept")
        return Joined(page.copy(steps = steps, queriesNote = note), masked)
    }

    private fun piece(step: SequenceStep, entry: HttpEntry): SequenceStep {
        val rest = entry.url.substringAfter("://", entry.url).let { u -> if (u.startsWith("/")) u else "/" + u.substringAfter('/', "") }
        return step.copy(
            method = entry.method,
            path = rest.substringBefore('?'),
            query = rest.substringAfter('?', "").takeIf { it.isNotEmpty() },
            url = entry.url,
            status = if (step.back) entry.status else null,
            durationMs = if (step.back) entry.durationMs else null,
            script = entry.interventions.takeIf { it.isNotEmpty() }?.joinToString("; ", transform = ::sentence),
            atMs = if (step.back) entry.timeMs else null,
            sizeBytes = if (step.back) entry.responseBody?.let { it.storedBytes } else null,
        )
    }

    /** "delayed the response 1500 ms (script 3f2a…)": the script's own words, else what was recorded. */
    fun sentence(i: InterventionRecord): String {
        val what = i.description?.trimEnd('.')?.takeIf { it.isNotBlank() } ?: listOfNotNull(
            i.changed.takeIf { it.isNotEmpty() }?.joinToString(", ", "changed ") { c -> c.name.lowercase().replace('_', '-') },
            i.delayMs?.let { "delayed $it ms" },
            "answered by the script".takeIf { i.mocked },
            "dropped".takeIf { i.dropped },
        ).joinToString(" · ").ifEmpty { "ran, changed nothing" }
        return "$what (script ${i.scriptName?.let { "\"$it\" " } ?: ""}${i.scriptId.take(4)}…)"
    }
}
