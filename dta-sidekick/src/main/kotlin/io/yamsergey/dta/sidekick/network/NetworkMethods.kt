package io.yamsergey.dta.sidekick.network

import kotlinx.serialization.json.JsonArray
import io.yamsergey.dta.protocol.network.ListEntrySource
import io.yamsergey.dta.protocol.layout.DegradationCodes
import io.yamsergey.dta.protocol.network.BodyCodec
import io.yamsergey.dta.protocol.network.BodyInfo
import io.yamsergey.dta.protocol.network.BodyPart
import io.yamsergey.dta.protocol.network.BodyRangeResult
import io.yamsergey.dta.protocol.network.JournalIdentityResult
import io.yamsergey.dta.protocol.network.JournalPageResult
import io.yamsergey.dta.protocol.network.ClearResult
import io.yamsergey.dta.protocol.network.Completeness
import io.yamsergey.dta.protocol.network.Coverage
import io.yamsergey.dta.protocol.network.HistoryContext
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.NetworkHistoryView
import io.yamsergey.dta.protocol.network.MatchLocation
import io.yamsergey.dta.protocol.network.NetworkBodyResult
import io.yamsergey.dta.protocol.network.NetworkEntry
import io.yamsergey.dta.protocol.network.NetworkEntryDetail
import io.yamsergey.dta.protocol.network.NetworkFilterEval
import io.yamsergey.dta.protocol.network.NetworkPage
import io.yamsergey.dta.protocol.network.NetworkQuery
import io.yamsergey.dta.protocol.network.WsConnectionEntry
import io.yamsergey.dta.protocol.network.WsMessageEntry
import io.yamsergey.dta.protocol.rpc.CapabilityStatus
import io.yamsergey.dta.protocol.rpc.DegradationMarker
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.protocol.rpc.InvalidParamsException
import io.yamsergey.dta.protocol.rpc.MethodRegistry
import io.yamsergey.dta.sidekick.network.store.NetworkStore
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * `network_list`, `network_entry`, `network_clear` (contract §2, §3, §5). Results are
 * raw: decoding and redaction are the daemon's job (one decoder, one redactor — VI).
 * Each result states its own degradations (III).
 */
class NetworkMethods(
    private val store: NetworkStore,
    /** Codes the network script contributes (feature 005: unavailable, not persisted). */
    private val scriptDegradations: () -> List<String> = { emptyList() },
    /** Feature 068: where feed events go (the sessions); none: no feed. */
    publish: ((Long, String, kotlinx.serialization.json.JsonElement?) -> Unit)? = null,
    private val captureStatus: () -> CapabilityStatus,
) {
    private val feed = publish?.let { NetworkFeed(store, it) }

    /** A session is gone: its feed subscription ends (feature 081, A3). */
    fun sessionClosed(session: Long) {
        feed?.sessionClosed(session)
    }

    fun install(registry: MethodRegistry) {
        registry.register("network_list") { ctx -> DtaJson.encodeToJsonElement(NetworkPage.serializer(), list(ctx.params)) }
        registry.register("network_entry") { ctx -> DtaJson.encodeToJsonElement(NetworkEntryDetail.serializer(), entry(ctx.params)) }
        registry.register("network_clear") { DtaJson.encodeToJsonElement(ClearResult.serializer(), clear()) }
        registry.register("network_body") { ctx ->
            DtaJson.encodeToJsonElement(NetworkBodyResult.serializer(), body(ctx.params, ctx::attachBinary))
        }
        // The host's side (feature 011): which journal, its records after a cursor, bodies by range.
        registry.register("network_identity") { DtaJson.encodeToJsonElement(JournalIdentityResult.serializer(), identity()) }
        registry.register("network_journal") { ctx -> DtaJson.encodeToJsonElement(JournalPageResult.serializer(), journal(ctx.params)) }
        registry.register("network_body_range") { ctx ->
            DtaJson.encodeToJsonElement(BodyRangeResult.serializer(), bodyRange(ctx.params, ctx::attachBinary))
        }
        registry.register("network_archived") { ctx ->
            DtaJson.encodeToJsonElement(io.yamsergey.dta.protocol.network.ArchiveAckResult.serializer(), archived(ctx.params))
        }
        // Feature 068: the journal as one feed from the position this computer read to.
        registry.register("network_feed_open") { ctx ->
            val params = runCatching { DtaJson.decodeFromJsonElement(io.yamsergey.dta.protocol.network.FeedOpenParams.serializer(), ctx.params ?: JsonObject(emptyMap())) }
                .getOrElse { throw InvalidParamsException("network_feed_open needs journalId and after") }
            val result = feed?.open(ctx.sessionId, params) ?: io.yamsergey.dta.protocol.network.FeedOpenResult(refused = io.yamsergey.dta.protocol.network.FeedOpenResult.NOT_PERSISTED)
            DtaJson.encodeToJsonElement(io.yamsergey.dta.protocol.network.FeedOpenResult.serializer(), result)
        }
        registry.register("network_feed_close") { ctx ->
            (ctx.params?.get("subscription") as? JsonPrimitive)?.content?.let { feed?.close(ctx.sessionId, it) }
            kotlinx.serialization.json.JsonObject(emptyMap())
        }
        registry.register("network_history_settings") { ctx ->
            DtaJson.encodeToJsonElement(io.yamsergey.dta.protocol.network.HistorySettings.serializer(), historySettings(ctx.params))
        }
    }

    /** Feature 066: a computer says what it has archived of this journal (research R1). */
    fun archived(params: JsonObject?): io.yamsergey.dta.protocol.network.ArchiveAckResult {
        val ack = runCatching { DtaJson.decodeFromJsonElement(io.yamsergey.dta.protocol.network.ArchiveAck.serializer(), params ?: JsonObject(emptyMap())) }
            .getOrElse { throw InvalidParamsException("network_archived needs journalId, hostId and through") }
        return store.acceptAck(ack)
    }

    /** Feature 066: the keep-on-device budget and warning size; params set either or both. */
    fun historySettings(params: JsonObject?): io.yamsergey.dta.protocol.network.HistorySettings {
        fun bytes(name: String): Long? = (params?.get(name) as? JsonPrimitive)?.let {
            it.content.toLongOrNull() ?: throw InvalidParamsException("$name must be a number of bytes")
        }
        val keep = bytes("keepBytes")
        val warn = bytes("warnBytes")
        return if (keep == null && warn == null) store.settings() else store.setSettings(keep, warn)
    }

    fun identity(): JournalIdentityResult = store.identity().let { JournalIdentityResult(it.journalId, it.reason, it.entries, it.persisted, context()) }

    fun journal(params: JsonObject?): JournalPageResult {
        val after = (params?.get("after") as? JsonPrimitive)?.takeIf { it.isString }?.content
        val limit = ((params?.get("limit") as? JsonPrimitive)?.content?.toIntOrNull() ?: JOURNAL_PAGE).coerceIn(1, MAX_JOURNAL_PAGE)
        val page = store.journal(after, limit)
        return JournalPageResult(page.journalId, page.records, page.next, page.end, smallBodies(store, page.records), page.remaining)
    }

    fun bodyRange(params: JsonObject?, attach: (ByteArray) -> Unit): BodyRangeResult {
        val id = (params?.get("id") as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw InvalidParamsException("network_body_range requires a string 'id'")
        val partName = (params["part"] as? JsonPrimitive)?.content
        val part = BodyPart.entries.firstOrNull { wireName(it) == partName }
            ?: throw InvalidParamsException("unknown part '$partName'; valid values: ${BodyPart.entries.joinToString(", ") { wireName(it) }}")
        val offset = (params["offset"] as? JsonPrimitive)?.content?.toLongOrNull()?.takeIf { it >= 0 }
            ?: throw InvalidParamsException("network_body_range requires an 'offset' of 0 or more")
        val length = (params["length"] as? JsonPrimitive)?.content?.toLongOrNull()?.takeIf { it > 0 }
            ?: throw InvalidParamsException("network_body_range requires a positive 'length'")
        val total = store.bodySize(id, part) ?: throw InvalidParamsException("no stored ${wireName(part)} body for $id (it may have been evicted or cleared)")
        var sent = 0L
        store.openBodyRange(id, part, offset, length)?.use { stream ->
            val buffer = ByteArray(CHUNK_BYTES)
            while (true) {
                val n = stream.read(buffer)
                if (n < 0) break
                if (n > 0) {
                    attach(buffer.copyOf(n))
                    sent += n
                }
            }
        }
        return BodyRangeResult(total, offset, sent)
    }

    /** The answers over the whole journal: the memory-only fallback, and the reference the host is checked against. */
    private val view = NetworkHistoryView.over(sources = { store.source(runOnly = false) }, context = ::context, bodyBytes = ::bodyBytes)

    /** What only the app knows, for whoever answers queries over its history (feature 011). */
    fun context(): HistoryContext = HistoryContext(store.runId, store.coverage(), captureStatus(), scriptDegradations() + if (store.isReading) listOf(io.yamsergey.dta.protocol.layout.DegradationCodes.NETWORK_HISTORY_LOADING) else emptyList())

    private fun currentRunContext() = HistoryContext(store.runId, store.coverage().copy(runEntries = store.currentRunEntries()), captureStatus(), scriptDegradations())

    /** Feature 081: the answers over this run alone — what a phone's list asks — need no earlier run, so they do not wait for them. */
    private val currentRunView = NetworkHistoryView.over(sources = { store.source(runOnly = true) }, context = ::currentRunContext, bodyBytes = ::bodyBytes)

    fun list(params: JsonObject?): NetworkPage {
        (params?.get("ids") as? JsonArray)?.let { ids ->
            return among(NetworkQuery.parse(JsonObject(params - "ids")), ids.mapNotNull { (it as? JsonPrimitive)?.content })
        }
        val query = NetworkQuery.parse(params)
        val thisRunOnly = !query.archive && query.archiveScope == null && query.resolved().first?.runs == io.yamsergey.dta.protocol.network.RunScope.CURRENT
        return (if (thisRunOnly) currentRunView else view).list(query)
    }

    /** 081 (D-432): [query] decided over the entries of [ids] alone: what a screen with a search on asks about new records. */
    private fun among(query: NetworkQuery, ids: List<String>): NetworkPage = NetworkHistoryView.over(
        sources = { ListEntrySource(store.latestOf(ids), store::get) },
        context = ::currentRunContext,
        bodyBytes = ::bodyBytes,
    ).list(query.copy(before = null, limit = ids.size.coerceIn(1, NetworkQuery.MAX_LIMIT)))

    fun entry(params: JsonObject?): NetworkEntryDetail {
        val id = (params?.get("id") as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw InvalidParamsException("network_entry requires a string 'id'")
        // An entry of this run (a socket's messages included) is found among this run's entries: the earlier runs are not read for it.
        val around = (params?.get("around") as? JsonPrimitive)?.takeIf { it.isString }?.content
        val limit = (params?.get("limit") as? JsonPrimitive)?.content?.let { it.toIntOrNull() ?: throw InvalidParamsException("limit is a whole number") }
            ?: NetworkEntryDetail.MAX_MESSAGES
        return (if (id.substringBefore(':') == store.runId) currentRunView else view).entry(id, around, limit)
    }

    /**
     * The stored wire bytes of one body, as binary continuation frames of [CHUNK_BYTES]
     * (contract §4). Never decoded or redacted here. A body whose file is gone comes back
     * as `dropped` with no frames — stated, not an error.
     */
    fun body(params: JsonObject?, attach: (ByteArray) -> Unit): NetworkBodyResult {
        val id = (params?.get("id") as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw InvalidParamsException("network_body requires a string 'id'")
        val partName = (params["part"] as? JsonPrimitive)?.content
        val part = BodyPart.entries.firstOrNull { wireName(it) == partName }
            ?: throw InvalidParamsException("unknown part '$partName'; valid values: ${BodyPart.entries.joinToString(", ") { wireName(it) }}")
        val entry = store.get(id) ?: throw InvalidParamsException(
            "unknown entry id $id; it may have been evicted (earliest stored: ${store.coverage().earliestMs?.let(NetworkHistoryView::iso) ?: "nothing stored"}); list entries with network list or network search for a valid id",
        )
        val info = NetworkHistoryView.bodyOf(entry, part) ?: throw InvalidParamsException("entry $id has no ${wireName(part)} body")

        val input = store.openBody(id, part)
        if (input == null) {
            if (info.storedBytes == 0L || info.completeness == Completeness.DROPPED) return NetworkBodyResult(info)
            return NetworkBodyResult(
                info.copy(completeness = Completeness.DROPPED, completenessReason = "body file is no longer stored (evicted or cleared)"),
            )
        }
        input.use { stream ->
            val buffer = ByteArray(CHUNK_BYTES)
            while (true) {
                var filled = 0
                while (filled < buffer.size) {
                    val n = stream.read(buffer, filled, buffer.size - filled)
                    if (n < 0) break
                    filled += n
                }
                if (filled > 0) attach(buffer.copyOf(filled))
                if (filled < buffer.size) break
            }
        }
        return NetworkBodyResult(info)
    }

    fun clear(): ClearResult {
        val removed = store.clear()
        return ClearResult(clearedEntries = removed, clearedAtMs = store.coverage().clearedAtMs ?: 0)
    }


    private fun wireName(part: BodyPart): String = DtaJson.encodeToJsonElement(BodyPart.serializer(), part).let { (it as JsonPrimitive).content }

    /** A stored body for `bodyContains`, Content-Encoding undone; raw bytes (decoded = false) when it cannot be. */
    private fun bodyBytes(entry: NetworkEntry, part: BodyPart): NetworkFilterEval.BodyBytes? {
        val info = NetworkHistoryView.bodyOf(entry, part) ?: return null
        val raw = store.openBody(entry.id, part)?.use { it.readBytes() } ?: return null
        val decoded = BodyCodec.decode(raw, info.encoding)
        return NetworkFilterEval.BodyBytes(decoded.bytes, decoded.decoded)
    }

    companion object {
        const val CHUNK_BYTES = 256 * 1024
        const val JOURNAL_PAGE = 500
        const val MAX_JOURNAL_PAGE = 5_000
    }


}
