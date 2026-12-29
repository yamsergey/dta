package io.yamsergey.dta.protocol.network

import io.yamsergey.dta.protocol.rpc.DegradationMarker
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Feature 071 (the find contract): one row of a streamed search — the entry as `network.list` shows it,
 * with its hits and where its filters matched, and its epoch when it is archived.
 */
@Serializable
data class FoundItem(
    val entry: NetworkEntry,
    val hits: List<SearchHit>? = null,
    val matches: List<MatchLocation>? = null,
    val fields: List<String>? = null,
    val archived: ArchivedMark? = null,
)

/** Feature 071: where a streamed search is. Only [DONE] says its whole scope was read. */
@Serializable
enum class FindState {
    /** Over the concurrent limit: it starts when one before it ends. */
    @SerialName("waiting") WAITING,
    @SerialName("searching") SEARCHING,
    /** The whole scope was read. */
    @SerialName("done") DONE,
    /** The caller's limit was reached; `next` continues. */
    @SerialName("limit") LIMIT,
    /** Stopped before the scope was read (`reason`): never complete. */
    @SerialName("stopped") STOPPED,
    @SerialName("failed") FAILED,
}

/** Feature 071: why a streamed search was stopped. */
@Serializable
enum class StopReason {
    /** `network.find.stop`: the stop control, a changed or cleared query, a closed tab. */
    @SerialName("stop") STOP,
    /** The client went away. */
    @SerialName("closed") CLOSED,
    /** The call was cancelled (an agent's cancel, Ctrl-C). */
    @SerialName("cancelled") CANCELLED,
}

/** Feature 071: one `network.found` event of a stream; the last one has a final [state]. */
@Serializable
data class FoundEvent(
    val stream: String,
    val state: FindState,
    val items: List<FoundItem>? = null,
    /** While [FindState.WAITING]: searches ahead of this one, this one included. */
    val position: Int? = null,
    /** With [FindState.LIMIT]: the cursor of the next page. */
    val next: String? = null,
    val reason: StopReason? = null,
    val error: String? = null,
    /** With [error]: the error code the same refusal has as a call's answer (`ErrorCodes`, `ClientErrorCodes`). */
    val code: Int? = null,
    /** With [error]: true when the app is there and did not answer, as a call's refusal says in `appStalled`. */
    val appStalled: Boolean? = null,
    /** What the search could not read, for the entries it read (content, never time). */
    val notSearched: List<String>? = null,
    val scope: HistoryScope? = null,
    val degraded: List<DegradationMarker>? = null,
    val saved: SavedFiltersApplied? = null,
    val redaction: RedactionInfo? = null,
) {
    val final: Boolean get() = state != FindState.WAITING && state != FindState.SEARCHING

    companion object {
        const val NAME = "network.found"
    }
}

/** Feature 071: how a walk of [NetworkHistoryView.find] ended: [next] when it reached its limit. */
data class FindEnd(val next: String?, val notSearched: List<String>?)

/**
 * Feature 071: a streamed search gathered into one answer — the `network.search` page of what it found,
 * with how it ended — for callers that want one document (MCP, `--json`). Equal to `network.search`'s
 * page for the same query and scope (FR-003), plus [state].
 */
class FindCollector {
    private val entries = ArrayList<EntryHits>()
    var final: FoundEvent? = null
        private set
    private var scope: HistoryScope? = null
    private var saved: SavedFiltersApplied? = null

    val found: Int get() = entries.size

    /** Takes one event; true when it was the final one. */
    fun take(e: FoundEvent): Boolean {
        e.items?.forEach { entries += EntryHits(it.entry.id, it.entry.timeMs, it.hits.orEmpty()) }
        e.scope?.let { scope = it }
        e.saved?.let { saved = it }
        if (e.final) final = e
        return e.final
    }

    fun page(): SearchPage = SearchPage(entries.toList(), next = final?.next, notSearched = final?.notSearched, degraded = final?.degraded, saved = saved, scope = final?.scope ?: scope, redaction = final?.redaction)

    /** The page as JSON with the stream's final `state` (and `reason` or `error`). */
    /** D-267 (077 FR-002): a search that ended done with nothing found says so and what was searched (the call's [params], not the plumbing). */
    fun nothingMatched(params: kotlinx.serialization.json.JsonObject, syntax: io.yamsergey.dta.protocol.answers.Syntax = io.yamsergey.dta.protocol.answers.Syntax.MCP): String? {
        if (entries.isNotEmpty() || final?.state != FindState.DONE) return null
        // D-451: with records of the device not read yet, nothing is known to be absent.
        if (((final?.scope ?: scope)?.hostLagRecords ?: 0) > 0) return null
        // D-285 (072): the answer says whether values are redacted for this connection; then the query's words are not echoed.
        val redacted = final?.redaction?.applied == true
        return io.yamsergey.dta.protocol.answers.NothingMatched.note(
            params, redacted, scope?.let { io.yamsergey.dta.protocol.answers.NothingMatched.scopeText(it.archive, it.explicit) }, "${io.yamsergey.dta.protocol.answers.NothingMatched.listKeeping(params, syntax)} without the query lists every entry",
        )
    }

    fun json(fields: List<String>? = null, params: kotlinx.serialization.json.JsonObject? = null, syntax: io.yamsergey.dta.protocol.answers.Syntax = io.yamsergey.dta.protocol.answers.Syntax.MCP): kotlinx.serialization.json.JsonObject {
        val whole = io.yamsergey.dta.protocol.rpc.DtaJson.encodeToJsonElement(SearchPage.serializer(), page()) as kotlinx.serialization.json.JsonObject
        val page = narrowed(whole, fields)
        val end = final
        return kotlinx.serialization.json.JsonObject(page + limitStop(page, end, syntax) + listOfNotNull(
            "state" to io.yamsergey.dta.protocol.rpc.DtaJson.encodeToJsonElement(FindState.serializer(), end?.state ?: FindState.STOPPED),
            end?.reason?.let { "reason" to io.yamsergey.dta.protocol.rpc.DtaJson.encodeToJsonElement(StopReason.serializer(), it) },
            end?.error?.let { "error" to kotlinx.serialization.json.JsonPrimitive(it) },
            params?.let { nothingMatched(it, syntax) }?.let { "note" to kotlinx.serialization.json.JsonPrimitive(it) },
        ))
    }

    private companion object {
        /**
         * D-296 (constitution X): a search that stopped at the call's limit says so: what follows is not counted (the search stopped reading), and
         * the cursor that reads on. `state` says `limit` too; an agent reads `omitted` and `how`.
         */
        fun limitStop(page: kotlinx.serialization.json.JsonObject, end: FoundEvent?, syntax: io.yamsergey.dta.protocol.answers.Syntax): Map<String, kotlinx.serialization.json.JsonElement> {
            val next = end?.next?.takeIf { end.state == FindState.LIMIT } ?: return emptyMap()
            val more = io.yamsergey.dta.protocol.answers.OmittedItem(io.yamsergey.dta.protocol.answers.OmittedItem.MORE, next = next, list = "entries")
            val said = (page["omitted"] as? kotlinx.serialization.json.JsonArray).orEmpty()
            return mapOf(
                "omitted" to kotlinx.serialization.json.JsonArray(said + io.yamsergey.dta.protocol.rpc.DtaJson.encodeToJsonElement(io.yamsergey.dta.protocol.answers.OmittedItem.serializer(), more)),
                "how" to kotlinx.serialization.json.JsonPrimitive("the search stopped at its limit of ${(page["entries"] as? kotlinx.serialization.json.JsonArray)?.size ?: 0} entries; more may match, they are not counted: read on with the cursor ${syntax.flag("network.search", "before", next)}"),
            )
        }

        /** 077 FR-003 (D-234): only [fields] of each found entry, and its `id`; an unknown field is refused naming the ones there are. */
        fun narrowed(page: kotlinx.serialization.json.JsonObject, fields: List<String>?): kotlinx.serialization.json.JsonObject {
            if (fields == null) return page
            val d = EntryHits.serializer().descriptor
            val valid = (0 until d.elementsCount).map { d.getElementName(it) }
            val unknown = fields.filter { it !in valid }
            if (unknown.isNotEmpty()) throw io.yamsergey.dta.protocol.rpc.InvalidParamsException("fields: ${unknown.joinToString { "'$it'" }} is not a field of a search result; they are ${valid.joinToString()}")
            val list = page["entries"] as? kotlinx.serialization.json.JsonArray ?: return page
            return kotlinx.serialization.json.JsonObject(page + ("entries" to kotlinx.serialization.json.JsonArray(list.map { e ->
                if (e is kotlinx.serialization.json.JsonObject) kotlinx.serialization.json.JsonObject(e.filterKeys { it == "id" || it in fields }) else e
            })))
        }
    }
}
