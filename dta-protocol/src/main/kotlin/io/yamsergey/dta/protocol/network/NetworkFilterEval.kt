package io.yamsergey.dta.protocol.network

import io.yamsergey.dta.protocol.rpc.DtaJson

/**
 * Evaluates a [NetworkFilter] against entries (FR-019..022): every field AND-combined,
 * the same rules for HTTP exchanges and WebSocket traffic. Pure; bodies and connection
 * URLs come through ports so it runs without a device.
 *
 * @param connectionUrl the URL of a WebSocket connection by id (a message matches `url`
 *   through its connection)
 * @param bodyBytes a stored body with its Content-Encoding undone where possible, null
 *   when not stored. Text bodies are searched as UTF-8 text, binary bodies as bytes for
 *   the needle's UTF-8 encoding (feature 006) — strings inside protobuf without a schema.
 */
class NetworkFilterEval(
    private val filter: NetworkFilter,
    private val liveRunId: String,
    private val connectionUrl: (String) -> String?,
    /** A binary body as its protobuf schema decodes it, as JSON; null when no schema decodes it (feature 011). */
    private val decoded: ((NetworkEntry, BodyPart) -> String?)? = null,
    /** Feature 051: a text message's envelope as its format reads it (whole text when known); null: none or binary. */
    private val envelope: ((WsMessageEntry) -> Envelope?)? = null,
    /** Feature 071: called while patterns match; throws to stop the answer (no time limit, FR-005). */
    private val check: () -> Unit = {},
    /** Match bodies as redacted (040, 053): a masked value is matched by nothing. */
    private val redact: Boolean = false,
    /** D-314 review: this computer holds none of the body and will not get it (the app no longer had it); false when it may still be copied. */
    private val bodyGone: (NetworkEntry, BodyPart) -> Boolean = { _, _ -> false },
    private val bodyBytes: (NetworkEntry, BodyPart) -> BodyBytes?,
) {
    /** [decoded] is false when the Content-Encoding could not be undone ([bytes] are as sent). */
    class BodyBytes(val bytes: ByteArray, val decoded: Boolean)

    /** Binary bodies `bodyContains` could not search — encoding not undone (stated in coverage.notSearched). */
    var binaryNotSearched = 0
        private set

    /** Binary bodies no schema decodes, searched as bytes only (stated when a decoder is given). */
    var binaryUndecoded = 0
        private set

    /**
     * D-314 (041 FR-004: no body is skipped without a count): bodies this computer holds none of (not copied from the app yet, or only a part of
     * them is here), which no body filter could look at. Binary or not.
     */
    var notCopied = 0
        private set

    /** Bodies this computer holds none of and will not get (the app no longer had them), which no body filter could look at. */
    var neverCopied = 0
        private set

    /** A body this computer holds none of; one with nothing stored (empty, or its exchange still running) is missing nothing (the guard NetworkSearch has). */
    private fun noBody(entry: NetworkEntry, info: BodyInfo, part: BodyPart) { if (info.storedBytes <= 0) return; if (bodyGone(entry, part)) neverCopied++ else notCopied++ }

    /** Decoded fields where the needle was found, by entry id. */
    val fieldPaths = LinkedHashMap<String, MutableList<String>>()

    private val needleBytes = HashMap<String, ByteArray>()

    /**
     * Where the body filters matched, by entry id: the first match per body of each `body:` / `req:` /
     * `resp:` text (D-034: every listed entry can show where its body filter matched) and pattern (053).
     * Kept only for entries the whole filter keeps.
     */
    val filterHits = LinkedHashMap<String, MutableList<SearchHit>>()

    /** The hits of the entry being matched, kept once it matches as a whole. */
    private var pending: MutableList<SearchHit>? = null

    /** Feature 053: binary bodies no schema decodes, which patterns do not look at. */
    var patternBinary = 0
        private set

    /** Bodies that cannot be redacted (neither JSON nor form), not matched while redacting. */
    var notRedactable = 0
        private set

    /** [text] of a body as an answer under redaction shows it; null when it cannot be redacted (counted). */
    private fun shown(text: String, contentType: String?): String? {
        if (!redact) return text
        return Redactor.body(text, contentType, "").text?.let { Redactor.plain(it) } ?: run { notRedactable++; null }
    }

    private val compiled = HashMap<String, java.util.regex.Pattern>()

    /** Null when [entry] does not match; otherwise where it matched (empty when no location applies). */
    fun matches(entry: NetworkEntry): List<MatchLocation>? {
        val found = ArrayList<SearchHit>()
        pending = found
        val out = try { match(entry) } finally { pending = null }
        if (out != null && found.isNotEmpty()) filterHits.getOrPut(entry.id) { mutableListOf() } += found
        return out
    }

    private fun match(entry: NetworkEntry): List<MatchLocation>? {
        val locations = mutableListOf<MatchLocation>()
        filter.kinds?.let { if (kindOf(entry) !in it) return null }
        filter.intervened?.let { wanted -> if (entry.interventions.isNotEmpty() != wanted) return null }
        filter.scriptId?.let { id ->
            val hit = if (id.equals(QueryLine.RULES, ignoreCase = true)) entry.interventions.any { it.rule }
            else entry.interventions.any { it.scriptId.startsWith(id, ignoreCase = true) }
            if (!hit) return null
        }
        filter.source?.let { if (sourceOf(entry) != it) return null }
        if (filter.runs == RunScope.CURRENT && entry.runId != liveRunId) return null
        filter.sinceMs?.let { if (entry.timeMs < it) return null }
        filter.untilMs?.let { if (entry.timeMs > it) return null }
        filter.method?.let { method ->
            if (entry !is HttpEntry || !entry.method.equals(method, ignoreCase = true)) return null
        }
        filter.status?.let { status ->
            val ok = when (entry) { is HttpEntry -> statusMatches(entry, status); is WsConnectionEntry -> socketStatus(entry, status); else -> false }
            if (!ok) return null
        }
        filter.url?.let { needle ->
            val url = urlOf(entry)?.let { if (redact) Redactor.plain(Redactor.url(it, "").first) else it }
            if (url == null || !url.contains(needle, ignoreCase = true)) return null
            locations += MatchLocation.URL
        }
        filter.host?.let { wanted -> if (!hostMatches(urlOf(entry), wanted)) return null }
        filter.exclude?.let { ex -> if (ex.any { excluded(it).matches(entry) != null }) return null }
        filter.activity?.let { needle -> if (entry !is LinkEntry || !entry.activity.contains(needle, ignoreCase = true)) return null }
        filter.delivery?.let { wanted ->
            if (entry !is LinkEntry || DtaJson.encodeToJsonElement(LinkDelivery.serializer(), entry.delivery).let { (it as kotlinx.serialization.json.JsonPrimitive).content } != wanted) return null
        }
        filter.direction?.let { d -> if (entry !is WsMessageEntry || entry.direction != d) return null }
        filter.frame?.let { f -> if (entry !is WsMessageEntry || entry.opcode != f) return null }
        filter.connection?.let { c ->
            val of = when (entry) { is WsConnectionEntry -> entry.id; is WsMessageEntry -> entry.connectionId; else -> null }
            if (of != c) return null
        }
        if (filter.envelopeType != null || filter.topic != null) {
            val env = (entry as? WsMessageEntry)?.takeIf { it.opcode == MessageOpcode.TEXT }?.let { m -> envelope?.invoke(m) ?: m.envelope } ?: return null
            filter.envelopeType?.let { t -> if (env.kind?.contains(t, ignoreCase = true) != true) return null }
            filter.topic?.let { t -> if (env.topic?.contains(t, ignoreCase = true) != true) return null }
        }
        filter.headerName?.let { name ->
            val headers = when (entry) {
                is HttpEntry -> entry.requestHeaders.orEmpty() + entry.responseHeaders.orEmpty()
                is WsConnectionEntry -> entry.handshakeHeaders.orEmpty()
                else -> return null
            }
            val value = filter.headerValue
            val shownHeaders = if (redact && value != null) Redactor.headers(headers, "").first.map { it.copy(value = Redactor.plain(it.value)) } else headers
            if (shownHeaders.none { it.name.equals(name, ignoreCase = true) && (value == null || it.value.contains(value, ignoreCase = true)) }) return null
        }
        filter.mime?.let { m ->
            val types = bodies(entry).mapNotNull { it.first.contentType } +
                ((entry as? HttpEntry)?.let { h -> (h.requestHeaders.orEmpty() + h.responseHeaders.orEmpty()).filter { it.name.equals("content-type", true) }.map { it.value } } ?: emptyList())
            if (types.none { it.contains(m, ignoreCase = true) }) return null
        }
        if (filter.minDurationMs != null || filter.maxDurationMs != null) {
            val d = (entry as? HttpEntry)?.durationMs ?: return null
            if (filter.minDurationMs != null && d < filter.minDurationMs) return null
            if (filter.maxDurationMs != null && d > filter.maxDurationMs) return null
        }
        if (filter.minSize != null || filter.maxSize != null) {
            val own = when (entry) {
                is HttpEntry -> listOfNotNull(entry.requestBody, entry.responseBody)
                is WsMessageEntry -> listOf(entry.payload)
                else -> return null
            }
            val size = own.sumOf { it.declaredBytes ?: it.storedBytes }
            if (filter.minSize != null && size < filter.minSize) return null
            if (filter.maxSize != null && size > filter.maxSize) return null
        }
        filter.requestContains?.let { needle ->
            if (entry !is HttpEntry) return null
            val hits = bodyHits(entry, needle) { it == BodyPart.REQUEST || it == BodyPart.APP_REQUEST }
            if (hits.isEmpty()) return null
            locations += hits
        }
        filter.responseContains?.let { needle ->
            if (entry !is HttpEntry) return null
            val hits = bodyHits(entry, needle) { it == BodyPart.RESPONSE || it == BodyPart.APP_RESPONSE }
            if (hits.isEmpty()) return null
            locations += hits
        }
        filter.bodyContains?.let { needle ->
            val hits = bodyHits(entry, needle) { true }
            if (hits.isEmpty()) return null
            locations += hits
        }
        filter.requestPattern?.let { p ->
            if (entry !is HttpEntry) return null
            locations += patternMatches(entry, p) { it == BodyPart.REQUEST || it == BodyPart.APP_REQUEST }.ifEmpty { return null }
        }
        filter.responsePattern?.let { p ->
            if (entry !is HttpEntry) return null
            locations += patternMatches(entry, p) { it == BodyPart.RESPONSE || it == BodyPart.APP_RESPONSE }.ifEmpty { return null }
        }
        filter.bodyPattern?.let { p ->
            locations += patternMatches(entry, p) { true }.ifEmpty { return null }
        }
        return locations.distinct()
    }

    private fun bodyHits(entry: NetworkEntry, needle: String, parts: (BodyPart) -> Boolean): List<MatchLocation> =
        bodies(entry).filter { parts(it.second) }.mapNotNull { (info, part) ->
            // D-314: bytes that are not here were not searched, by a schema or as bytes: they are counted as not copied.
            val body = bodyBytes(entry, part) ?: run { noBody(entry, info, part); return@mapNotNull null }
            decodedHit(entry, info, part, needle)?.let { return@mapNotNull it }
            val at = firstIn(entry, info, part, needle, body) ?: return@mapNotNull null
            pending?.add(SearchHit(entry.id, place(part), needle, at.start, at.end, at.excerpt, part, binary = at.binary))
            location(part, info.binary)
        }.distinct()

    private fun pattern(text: String) = compiled.getOrPut(text) {
        when (val c = BodyPattern.compile(text)) {
            is BodyPattern.Result.Ok -> c.pattern
            is BodyPattern.Result.Bad -> throw io.yamsergey.dta.protocol.rpc.InvalidParamsException("body pattern /$text/: ${c.reason}")
        }
    }

    /** Feature 053: the bodies of [entry] in [parts] where [text] matches, to the end; records the spans. */
    private fun patternMatches(entry: NetworkEntry, text: String, parts: (BodyPart) -> Boolean): List<MatchLocation> {
        val p = pattern(text)
        return bodies(entry).filter { parts(it.second) }.mapNotNull { (info, part) ->
            val body = bodyBytes(entry, part) ?: run { noBody(entry, info, part); return@mapNotNull null }
            val decodedJson = if (info.binary) {
                decoded?.invoke(entry, part) ?: run { patternBinary++; return@mapNotNull null }
            } else null
            val haystack = (if (decodedJson != null) shown(decodedJson, "application/json") else shown(String(body.bytes, Charsets.UTF_8), info.contentType))
                ?: return@mapNotNull null
            val found = BodyPattern.find(p, haystack, check) ?: return@mapNotNull null
            pending?.add(SearchHit(
                entry.id, place(part), "/$text/", found.first, found.second,
                Fuzzy.excerpt(haystack, Fuzzy.Span(found.first, found.second)), part,
            ))
            if (decodedJson != null) {
                val paths = DecodedFields.paths(haystack) { v -> BodyPattern.find(p, v, check) != null }
                if (paths.isNotEmpty()) fieldPaths.getOrPut(entry.id) { mutableListOf() } += paths
                when (part) {
                    BodyPart.REQUEST, BodyPart.APP_REQUEST -> MatchLocation.REQUEST_BODY_DECODED
                    BodyPart.RESPONSE, BodyPart.APP_RESPONSE -> MatchLocation.RESPONSE_BODY_DECODED
                    BodyPart.MESSAGE, BodyPart.APP_MESSAGE -> MatchLocation.PAYLOAD_DECODED
                }
            } else location(part, false)
        }.distinct()
    }

    private fun place(part: BodyPart) = when (part) {
        BodyPart.REQUEST, BodyPart.APP_REQUEST -> SearchPlace.REQUEST_BODY
        BodyPart.RESPONSE, BodyPart.APP_RESPONSE -> SearchPlace.RESPONSE_BODY
        BodyPart.MESSAGE, BodyPart.APP_MESSAGE -> SearchPlace.PAYLOAD
    }

    private fun urlOf(entry: NetworkEntry): String? = when (entry) {
        is HttpEntry -> entry.url
        is WsConnectionEntry -> entry.url
        is WsMessageEntry -> entry.url ?: connectionUrl(entry.connectionId)
        is LinkEntry -> entry.uri
    }

    /** Evaluators for the exclusions, made once; their not-searched counts add to this one's. */
    private val exclusions = HashMap<NetworkFilter, NetworkFilterEval>()

    private fun excluded(f: NetworkFilter): NetworkFilterEval = exclusions.getOrPut(f) {
        NetworkFilterEval(f, liveRunId, connectionUrl, decoded, envelope, check, redact, bodyGone, bodyBytes)
    }

    /** Not searched by the exclusions' body searches. */
    val excludedNotSearched: Int get() = exclusions.values.sumOf { it.binaryNotSearched }

    /** Feature 053: binary bodies patterns did not look at, here and in the exclusions. */
    val patternBinaryAll: Int get() = patternBinary + exclusions.values.sumOf { it.patternBinary }

    /** Bodies no filter could look at because this computer holds none of them, here and in the exclusions. */
    val notCopiedAll: Int get() = notCopied + exclusions.values.sumOf { it.notCopied }

    /** Bodies no filter could look at because this computer holds no copy and will get none, here and in the exclusions. */
    val neverCopiedAll: Int get() = neverCopied + exclusions.values.sumOf { it.neverCopied }

    /** Bodies not matched because they cannot be redacted, here and in the exclusions (patterns and text alike). */
    val notRedactableAll: Int get() = notRedactable + exclusions.values.sumOf { it.notRedactable }

    /** The decoded location when a schema decodes the body and a field holds the needle. */
    private fun decodedHit(entry: NetworkEntry, info: BodyInfo, part: BodyPart, needle: String): MatchLocation? {
        val decode = decoded ?: return null
        if (!info.binary) return null
        val json = decode(entry, part)?.let { shown(it, "application/json") ?: return null }
        if (json == null) {
            binaryUndecoded++
            return null
        }
        val paths = DecodedFields.paths(json, needle, ignoreCase = true)
        if (paths.isEmpty()) return null
        fieldPaths.getOrPut(entry.id) { mutableListOf() } += paths
        // In the decoded JSON as network.body gives it; a value written escaped there is named by its field.
        val at = json.indexOf(needle, ignoreCase = true)
        pending?.add(
            if (at >= 0) SearchHit(entry.id, place(part), needle, at, at + needle.length, Fuzzy.excerpt(json, Fuzzy.Span(at, at + needle.length)), part)
            else SearchHit(entry.id, place(part), needle, 0, 0, Fuzzy.Excerpt("field ${paths.first()}", 0, 0), part),
        )
        return when (part) {
            BodyPart.REQUEST, BodyPart.APP_REQUEST -> MatchLocation.REQUEST_BODY_DECODED
            BodyPart.RESPONSE, BodyPart.APP_RESPONSE -> MatchLocation.RESPONSE_BODY_DECODED
            BodyPart.MESSAGE, BodyPart.APP_MESSAGE -> MatchLocation.PAYLOAD_DECODED
        }
    }

    /** Where `body:` text first is: [start]..[end] in the body's text (in its bytes when [binary]). */
    private class Found(val start: Int, val end: Int, val excerpt: Fuzzy.Excerpt, val binary: Boolean)

    private fun firstIn(entry: NetworkEntry, info: BodyInfo, part: BodyPart, needle: String, body: BodyBytes): Found? {
        if (!info.binary) {
            val text = shown(String(body.bytes, Charsets.UTF_8), info.contentType) ?: return null
            val at = text.indexOf(needle, ignoreCase = true).takeIf { it >= 0 } ?: return null
            return Found(at, at + needle.length, Fuzzy.excerpt(text, Fuzzy.Span(at, at + needle.length)), false)
        }
        if (redact) {
            // Bytes no schema decodes cannot be redacted, so they are not matched while redacting.
            notRedactable++
            return null
        }
        if (!body.decoded) {
            binaryNotSearched++
            return null
        }
        val n = needleBytes.getOrPut(needle) { needle.toByteArray(Charsets.UTF_8) }
        val at = indexOf(body.bytes, n).takeIf { it >= 0 } ?: return null
        return Found(at, at + n.size, binaryExcerpt(body.bytes, at, at + n.size), true)
    }

    /** The bytes around a match as Latin-1, unprintable ones as dots (as search words' binary hits show them). */
    private fun binaryExcerpt(bytes: ByteArray, start: Int, end: Int): Fuzzy.Excerpt {
        val from = (start - 40).coerceAtLeast(0)
        val to = (end + 40).coerceAtMost(bytes.size)
        val window = String(bytes, from, to - from, Charsets.ISO_8859_1)
        val e = Fuzzy.excerpt(window, Fuzzy.Span(start - from, end - from))
        val pre = if (from > 0 && !e.text.startsWith("…")) "…" else ""
        val post = if (to < bytes.size && !e.text.endsWith("…")) "…" else ""
        val text = pre + e.text.map { c -> if (c.code in 32..126 || c == '…') c else '.' }.joinToString("") + post
        return Fuzzy.Excerpt(text, e.start + pre.length, e.end + pre.length)
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        if (needle.isEmpty()) return 0
        val first = needle[0]
        val last = haystack.size - needle.size
        var i = 0
        while (i <= last) {
            if (haystack[i] == first) {
                var j = 1
                while (j < needle.size && haystack[i + j] == needle[j]) j++
                if (j == needle.size) return i
            }
            i++
        }
        return -1
    }

    private fun bodies(entry: NetworkEntry): List<Pair<BodyInfo, BodyPart>> = when (entry) {
        is HttpEntry -> listOfNotNull(
            entry.requestBody?.let { it to BodyPart.REQUEST },
            entry.responseBody?.let { it to BodyPart.RESPONSE },
            entry.appRequest?.body?.let { it to BodyPart.APP_REQUEST },
            entry.appResponse?.body?.let { it to BodyPart.APP_RESPONSE },
        )
        is WsMessageEntry -> listOfNotNull(entry.payload to BodyPart.MESSAGE, entry.appPayload?.let { it to BodyPart.APP_MESSAGE })
        is WsConnectionEntry, is LinkEntry -> emptyList()
    }

    private fun location(part: BodyPart, binary: Boolean) = when (part) {
        BodyPart.REQUEST, BodyPart.APP_REQUEST -> if (binary) MatchLocation.REQUEST_BODY_BINARY else MatchLocation.REQUEST_BODY
        BodyPart.RESPONSE, BodyPart.APP_RESPONSE -> if (binary) MatchLocation.RESPONSE_BODY_BINARY else MatchLocation.RESPONSE_BODY
        BodyPart.MESSAGE, BodyPart.APP_MESSAGE -> if (binary) MatchLocation.PAYLOAD_BINARY else MatchLocation.PAYLOAD
    }

    private fun socketStatus(entry: WsConnectionEntry, status: String): Boolean = when (status) {
        "open" -> entry.state == WsState.OPEN
        "closed" -> entry.state == WsState.CLOSED
        "failed" -> entry.state == WsState.FAILED
        "error" -> entry.state == WsState.FAILED || entry.closeCode == 1006
        "connecting", "pending" -> entry.state == WsState.CONNECTING
        else -> status.length == 4 && entry.closeCode == status.toIntOrNull()
    }

    private fun statusMatches(entry: HttpEntry, status: String): Boolean = when {
        status == "failed" -> entry.state == HttpState.FAILED
        status == "error" -> entry.state == HttpState.FAILED || (entry.status ?: 0) >= 400
        status == "pending" -> entry.state == HttpState.PENDING
        status.endsWith("xx") -> entry.status?.let { it / 100 == status[0].digitToInt() } == true
        else -> status.length == 3 && status.toIntOrNull()?.let { entry.status == it } == true
    }

    companion object {
        /** [wanted] is a host (`api.example.test`) or `*.example.test` (any subdomain); case-insensitive. */
        fun hostMatches(url: String?, wanted: String): Boolean {
            val host = url?.let { hostOf(it) } ?: return false
            val w = wanted.lowercase()
            return if (w.startsWith("*.")) host.endsWith(w.drop(1)) else host == w
        }

        /** The host of [url] without port or credentials, lower case. */
        fun hostOf(url: String): String? {
            val afterScheme = url.substringAfter("://", url)
            val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#').substringAfterLast('@')
            val host = if (authority.startsWith("[")) authority.substringBefore(']') + "]" else authority.substringBefore(':')
            return host.lowercase().takeIf { it.isNotEmpty() }
        }

        fun kindOf(entry: NetworkEntry): EntryKind = when (entry) {
            is HttpEntry -> EntryKind.HTTP
            is WsConnectionEntry -> EntryKind.WS_CONNECTION
            is WsMessageEntry -> EntryKind.WS_MESSAGE
            is LinkEntry -> EntryKind.LINK
        }
    }

    /** Feature 061: `webview`, `custom-tab`, else `app`. */
    private fun sourceOf(entry: NetworkEntry): String = when (entry.library) {
        NetworkLibraries.WEBVIEW -> "webview"
        NetworkLibraries.CUSTOM_TAB -> "custom-tab"
        else -> "app"
    }
}
