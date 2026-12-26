package io.yamsergey.dta.sidekick.network.script

import io.yamsergey.dta.protocol.network.ChangedField
import io.yamsergey.dta.protocol.network.InterventionRecord
import io.yamsergey.dta.protocol.network.ScriptHandler
import io.yamsergey.dta.protocol.network.ScriptOrigin

/** Script results → the [InterventionRecord]s on a captured entry (FR-016): one per script that acted. Pure. */
object InterventionDiff {

    /** One record per script of the chain that did something visible (no effect, delay, throttle, cut or error: none). */
    fun records(handler: ScriptHandler, result: ScriptResult<*>): List<InterventionRecord> =
        result.parts.mapNotNull { record(it.script, handler, it.result) }

    /** Null when the handler did nothing visible (no effect, delay, throttle, cut or error). */
    fun record(script: ScriptRef, handler: ScriptHandler, result: ScriptResult<*>): InterventionRecord? {
        val effect = result.effect
        val acted = effect != Effect.None || result.delayMs > 0 || result.throttleBytesPerSecond != null || result.closes.isNotEmpty()
        if (!acted && result.error == null) return null
        return InterventionRecord(
            scriptId = script.id,
            scriptName = script.name,
            rule = script.origin == ScriptOrigin.RULE,
            handlers = if (acted) listOf(handler) else emptyList(),
            changed = (effect as? Effect.Change<*>)?.let { changedFields(it.change) } ?: emptyList(),
            delayMs = result.delayMs.takeIf { it > 0 },
            scriptMs = result.scriptMs,
            throttleBytesPerSecond = result.throttleBytesPerSecond,
            mocked = effect is Effect.Mock,
            dropped = effect == Effect.Drop,
            closedConnection = result.closes.isNotEmpty(),
            error = result.error,
            description = result.description,
        )
    }

    /**
     * [records] for an exchange the script's wait was not part of: no delay, and no record at all of a script that only waited —
     * what it said about itself ("delay 1.5 s (rule)") names the wait, so it goes with it.
     */
    fun withoutDelay(records: List<InterventionRecord>): List<InterventionRecord> = records.mapNotNull { r ->
        if (r.delayMs == null) return@mapNotNull r
        val rest = r.copy(delayMs = null)
        rest.takeIf { it.changed.isNotEmpty() || it.throttleBytesPerSecond != null || it.mocked || it.dropped || it.closedConnection || it.error != null }
    }

    /** Joins two lists of records (the request's and the response's, or an earlier and a later one): one record per script, in first-seen order. */
    fun merge(a: List<InterventionRecord>, b: List<InterventionRecord>): List<InterventionRecord> {
        if (a.isEmpty()) return b
        if (b.isEmpty()) return a
        val byScript = LinkedHashMap<String, InterventionRecord>()
        for (r in a + b) byScript[r.scriptId] = byScript[r.scriptId]?.let { mergeOne(it, r) } ?: r
        return byScript.values.toList()
    }

    private fun mergeOne(a: InterventionRecord, b: InterventionRecord) = InterventionRecord(
        scriptId = b.scriptId,
        scriptName = b.scriptName ?: a.scriptName,
        rule = a.rule || b.rule,
        handlers = (a.handlers + b.handlers).distinct(),
        changed = (a.changed + b.changed).distinct(),
        delayMs = if (a.delayMs == null && b.delayMs == null) null else (a.delayMs ?: 0) + (b.delayMs ?: 0),
        scriptMs = a.scriptMs + b.scriptMs,
        throttleBytesPerSecond = b.throttleBytesPerSecond ?: a.throttleBytesPerSecond,
        mocked = a.mocked || b.mocked,
        dropped = a.dropped || b.dropped,
        closedConnection = a.closedConnection || b.closedConnection,
        error = listOfNotNull(a.error, b.error).joinToString("; ").ifEmpty { null },
        description = listOfNotNull(a.description, b.description).joinToString("; ").ifEmpty { null },
    )

    private fun changedFields(change: Any?): List<ChangedField> = when (change) {
        is RequestChange -> listOfNotNull(
            change.url?.let { ChangedField.URL },
            change.method?.let { ChangedField.METHOD },
            change.headers?.let { ChangedField.HEADERS },
            change.body?.let { ChangedField.BODY },
        )
        is ResponseChange -> listOfNotNull(
            change.status?.let { ChangedField.STATUS },
            change.headers?.let { ChangedField.HEADERS },
            change.body?.let { ChangedField.BODY },
        )
        is MessageChange -> listOf(ChangedField.PAYLOAD)
        else -> emptyList()
    }
}
