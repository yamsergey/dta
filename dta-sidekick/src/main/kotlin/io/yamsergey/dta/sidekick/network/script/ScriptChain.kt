package io.yamsergey.dta.sidekick.network.script

import io.yamsergey.dta.protocol.network.ScriptHandler

/**
 * The enabled scripts of the list as one callable, in list order (protocol 4): each script sees the
 * previous one's result. The combined [ScriptResult] is what the adapter applies; its `parts` say what each
 * script did, for the entry's interventions and the per-script counters. A script that fails passes the traffic
 * on unchanged to the next one (FR-021); a drop or a mock ends the chain.
 */
class ScriptChain internal constructor(entries: List<ScriptEntry>) {

    /** A call in flight keeps the scripts it started with (FR-015): their compiled forms, as they were when the chain was built. */
    private class Member(val ref: ScriptRef, val compiled: CompiledScript)

    private val members: List<Member> = entries.mapNotNull { e -> e.compiled?.let { Member(e.ref, it) } }

    val handlers: Set<ScriptHandler> = members.flatMap { it.compiled.handlers }.toSet()

    /** Ids of the scripts in this chain, in order. */
    val ids: List<String> get() = members.map { it.ref.id }

    fun onRequest(request: ScriptRequest): ScriptResult<RequestChange> =
        run(ScriptHandler.REQUEST, request, { s, r -> s.onRequest(r) }, ::applyRequest, ::mergeRequest)

    fun onResponse(response: ScriptResponse, request: ScriptRequest): ScriptResult<ResponseChange> =
        run(ScriptHandler.RESPONSE, response, { s, r -> s.onResponse(r, request) }, ::applyResponse, ::mergeResponse)

    fun onWsSend(message: ScriptMessage, connection: ScriptConnection): ScriptResult<MessageChange> =
        run(ScriptHandler.WS_SEND, message, { s, m -> s.onWsSend(m, connection) }, ::applyMessage, ::mergeMessage)

    fun onWsReceive(message: ScriptMessage, connection: ScriptConnection): ScriptResult<MessageChange> =
        run(ScriptHandler.WS_RECEIVE, message, { s, m -> s.onWsReceive(m, connection) }, ::applyMessage, ::mergeMessage)

    private inline fun <S, C> run(
        handler: ScriptHandler,
        start: S,
        call: (CompiledScript, S) -> ScriptResult<C>,
        apply: (S, C) -> S,
        merge: (C?, C) -> C,
    ): ScriptResult<C> {
        var subject = start
        var change: C? = null
        var ended: Effect<C>? = null
        var delay = 0L
        var hold = 0L
        var scriptMs = 0L
        var throttle: Long? = null
        val errors = mutableListOf<String>()
        val words = mutableListOf<String>()
        val closes = mutableListOf<String>()
        val parts = mutableListOf<ScriptPart>()
        for (member in members) {
            val compiled = member.compiled
            if (handler !in compiled.handlers) continue
            val result = call(compiled, subject)
            parts += ScriptPart(member.ref, handler, result)
            delay += result.delayMs
            hold += result.holdMs
            scriptMs += result.scriptMs
            result.throttleBytesPerSecond?.let { throttle = it }
            result.error?.let { errors += it }
            result.description?.let { words += it }
            closes += result.closes.filter { it !in closes }
            when (val effect = result.effect) {
                is Effect.Change -> {
                    change = merge(change, effect.change)
                    subject = apply(subject, effect.change)
                }
                Effect.Drop, is Effect.Mock -> {
                    ended = effect
                }
                Effect.None -> Unit
            }
            if (ended != null) break
        }
        return ScriptResult(
            effect = ended ?: change?.let { Effect.Change(it) } ?: Effect.None,
            delayMs = delay,
            holdMs = hold,
            scriptMs = scriptMs,
            throttleBytesPerSecond = throttle,
            error = errors.joinToString("; ").ifEmpty { null },
            description = ScriptGlobals.shortDescription(words.joinToString("; ")),
            closes = closes,
            parts = parts,
        )
    }

    private fun applyRequest(r: ScriptRequest, c: RequestChange) = r.copy(
        url = c.url ?: r.url,
        method = c.method ?: r.method,
        headers = c.headers ?: r.headers,
        body = c.body?.let { bytes -> BodySource(r.body?.contentType, r.body?.binary ?: false) { bytes } } ?: r.body,
    )

    private fun mergeRequest(a: RequestChange?, b: RequestChange) =
        if (a == null) b else RequestChange(b.url ?: a.url, b.method ?: a.method, b.headers ?: a.headers, b.body ?: a.body)

    private fun applyResponse(r: ScriptResponse, c: ResponseChange) = r.copy(
        status = c.status ?: r.status,
        headers = c.headers ?: r.headers,
        body = c.body?.let { bytes -> BodySource(r.body?.contentType, r.body?.binary ?: false) { bytes } } ?: r.body,
    )

    private fun mergeResponse(a: ResponseChange?, b: ResponseChange) =
        if (a == null) b else ResponseChange(b.status ?: a.status, b.headers ?: a.headers, b.body ?: a.body)

    private fun applyMessage(m: ScriptMessage, c: MessageChange): ScriptMessage = when {
        c.text != null -> ScriptMessage(c.text, null, false)
        c.bytes != null -> ScriptMessage(null, c.bytes, true)
        else -> m
    }

    private fun mergeMessage(a: MessageChange?, b: MessageChange) = b
}
