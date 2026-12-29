package io.yamsergey.dta.present.network

import io.yamsergey.dta.protocol.network.Direction
import io.yamsergey.dta.protocol.network.Header
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.MessageOpcode
import io.yamsergey.dta.protocol.network.WsConnectionEntry
import io.yamsergey.dta.protocol.network.WsMessageEntry
import io.yamsergey.dta.protocol.network.WsState
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import io.yamsergey.dta.present.Clock

/**
 * HAR 1.2 (feature 026), as browsers' developer tools and proxies import it. WebSocket traffic
 * follows Chrome: a `websocket` entry with `_webSocketMessages`. DTA's own fields start with `_`.
 */
object Har {
    /** A body for the file: [text] as text, or base64 of binary bytes; null [text] with a [comment] when it is not stored. */
    data class Content(val mimeType: String?, val size: Long, val text: String?, val base64: Boolean = false, val comment: String? = null)

    /** A body the file does not carry: it keeps the size the entry knows for it (never 0 for a body that was there), and [why]. */
    fun leftOut(info: io.yamsergey.dta.protocol.network.BodyInfo, why: String) =
        Content(info.contentType, info.storedBytes.takeIf { it > 0 } ?: info.declaredBytes ?: 0, null, comment = why)

    /**
     * HAR's `bodySize`: what went over the wire, still encoded; [Content.size] is what the file holds, which masking and
     * decoding change. A body kept in part has the size its sender declared.
     */
    private fun wireSize(info: io.yamsergey.dta.protocol.network.BodyInfo?, content: Content): Long {
        if (info == null) return content.size
        return if (info.completeness == io.yamsergey.dta.protocol.network.Completeness.COMPLETE) info.storedBytes
        else maxOf(info.storedBytes, info.declaredBytes ?: 0)
    }

    fun http(e: HttpEntry, request: Content?, response: Content?): JsonObject = buildJsonObject {
        put("startedDateTime", iso(e.timeMs))
        put("time", e.durationMs ?: 0)
        put("request", buildJsonObject {
            put("method", e.method)
            put("url", e.url)
            put("httpVersion", httpVersion(e.protocol))
            put("cookies", JsonArray(emptyList()))
            put("headers", headers(e.requestHeaders))
            put("queryString", query(e.url))
            request?.let { body ->
                put("postData", buildJsonObject {
                    put("mimeType", body.mimeType ?: "")
                    body.text?.let { put("text", it) }
                    if (body.base64) put("_encoding", "base64")
                    body.comment?.let { put("comment", it) }
                })
            }
            put("headersSize", -1)
            put("bodySize", request?.let { wireSize(e.requestBody, it) } ?: 0)
        })
        put("response", buildJsonObject {
            put("status", e.status ?: 0)
            put("statusText", "")
            put("httpVersion", httpVersion(e.protocol))
            put("cookies", JsonArray(emptyList()))
            put("headers", headers(e.responseHeaders))
            put("content", content(response))
            put("redirectURL", e.responseHeaders?.firstOrNull { it.name.equals("Location", true) }?.value ?: "")
            put("headersSize", -1)
            put("bodySize", response?.let { wireSize(e.responseBody, it) } ?: -1)
        })
        put("cache", JsonObject(emptyMap()))
        put("timings", timings(e.durationMs ?: 0))
        e.failure?.let { put("_error", it) }
        put("_dta", dta(e.id, e.library, e.state.name.lowercase()))
    }

    fun webSocket(c: WsConnectionEntry, messages: List<Pair<WsMessageEntry, Content?>>): JsonObject = buildJsonObject {
        put("startedDateTime", iso(c.timeMs))
        val time = ((c.openedAtMs ?: c.timeMs) - c.timeMs).coerceAtLeast(0)
        put("time", time)
        put("request", buildJsonObject {
            put("method", "GET")
            put("url", c.url)
            put("httpVersion", "HTTP/1.1")
            put("cookies", JsonArray(emptyList()))
            put("headers", headers(c.handshakeHeaders))
            put("queryString", query(c.url))
            put("headersSize", -1)
            put("bodySize", 0)
        })
        put("response", buildJsonObject {
            put("status", if (c.openedAtMs != null || c.state == WsState.OPEN || c.state == WsState.CLOSED) 101 else 0)
            put("statusText", "")
            put("httpVersion", "HTTP/1.1")
            put("cookies", JsonArray(emptyList()))
            put("headers", JsonArray(emptyList()))
            put("content", content(null))
            put("redirectURL", "")
            put("headersSize", -1)
            put("bodySize", 0)
        })
        put("cache", JsonObject(emptyMap()))
        put("timings", timings(time))
        put("_resourceType", "websocket")
        put("_webSocketMessages", buildJsonArray { messages.forEach { (m, body) -> add(message(m, body)) } })
        (c.failure ?: c.closeReason?.let { "closed ${c.closeCode ?: ""} $it".trim() })?.let { put("_error", it) }
        put("_dta", dta(c.id, c.library, c.state.name.lowercase()))
    }

    /** One of a connection's `_webSocketMessages`. */
    fun message(m: WsMessageEntry, body: Content?): JsonObject = buildJsonObject {
        put("type", if (m.direction == Direction.OUT) "send" else "receive")
        put("time", m.timeMs / 1000.0)
        put("opcode", if (m.opcode == MessageOpcode.TEXT) 1 else 2)
        put("data", body?.text ?: "")
        body?.comment?.let { put("_comment", it) }
    }

    /**
     * [c]'s entry cut where its messages go (D-419): the text before them and after them, so a file takes any number of
     * [message]s one at a time, commas between them.
     */
    fun webSocketAround(c: WsConnectionEntry): Pair<String, String> {
        val rest = JsonObject(webSocket(c, emptyList()) - "_webSocketMessages").toString()
        return rest.dropLast(1) + ",\"_webSocketMessages\":[" to "]}"
    }

    /** Feature 072: whether the file is redacted, and what was masked (place, fingerprint, length); [more] were masked beyond the list. */
    data class Redaction(val applied: Boolean, val masked: List<io.yamsergey.dta.protocol.network.MaskedLocation> = emptyList(), val more: Int = 0, val fingerprints: Boolean = true)

    fun document(entries: List<JsonObject>, version: String, redaction: Redaction = Redaction(false), note: String? = null): JsonObject = buildJsonObject {
        put("log", buildJsonObject {
            put("version", "1.2")
            note?.let { put("comment", it) }
            put("creator", buildJsonObject {
                put("name", "DTA"); put("version", version)
                put("comment", if (redaction.applied) "redacted: secrets are masked as [redacted len=N${if (redaction.fingerprints) " #fingerprint" else ""}]; _dta.redaction lists where" else "unredacted: this file holds secrets as they were sent")
            })
            put("_dta", buildJsonObject {
                put("redaction", buildJsonObject {
                    put("applied", redaction.applied)
                    if (redaction.applied) {
                        put("masked", JsonArray(redaction.masked.map { m -> buildJsonObject { put("place", m.place); m.fingerprint?.let { put("fingerprint", it) }; m.length?.let { put("length", it) } } }))
                        if (redaction.more > 0) put("moreMasked", redaction.more)
                    }
                })
            })
            put("pages", JsonArray(emptyList()))
            put("entries", JsonArray(entries))
        })
    }

    private fun content(body: Content?) = buildJsonObject {
        put("size", body?.size ?: 0)
        put("mimeType", body?.mimeType ?: "")
        body?.text?.let { put("text", it) }
        if (body?.base64 == true) put("encoding", "base64")
        body?.comment?.let { put("comment", it) }
    }

    private fun timings(wait: Long) = buildJsonObject {
        put("blocked", -1); put("dns", -1); put("connect", -1); put("ssl", -1)
        put("send", 0); put("wait", wait); put("receive", 0)
    }

    private fun dta(id: String, library: String, state: String) = buildJsonObject {
        put("id", id); put("library", library); put("state", state)
    }

    private fun headers(list: List<Header>?) = buildJsonArray {
        list.orEmpty().forEach { h -> add(buildJsonObject { put("name", h.name); put("value", h.value) }) }
    }

    private val MASK = Regex("""\[redacted len=\d+(?: #[0-9a-f]+)?]""")
    private val PLACE = Regex("\u0000(\\d+)\u0000")

    private fun query(url: String) = buildJsonArray {
        // Cut by hand: a masked value ("[redacted len=14]") or a URL as an app wrote it is not one `URI` reads.
        // A mask has a space and a '#' of its own: it is taken out while the query is cut, then put back.
        val masks = ArrayList<String>()
        val plain = MASK.replace(url) { masks += it.value; "\u0000${masks.size - 1}\u0000" }
        fun whole(part: String) = if (masks.isEmpty()) part else PLACE.replace(part) { masks[it.groupValues[1].toInt()] }
        val raw = plain.substringBefore('#').substringAfter('?', "")
        raw.split('&').filter { it.isNotEmpty() }.forEach { pair ->
            val (k, v) = pair.split('=', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
            add(buildJsonObject { put("name", whole(decode(k))); put("value", whole(decode(v))) })
        }
    }

    /** Form-style percent decoding as `URLDecoder` does it ('+' is a space); malformed escapes keep the text as it was. */
    private fun decode(s: String): String {
        if ('%' !in s && '+' !in s) return s
        val out = java.io.ByteArrayOutputStream(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c == '+' -> { out.write(' '.code); i++ }
                c == '%' -> {
                    val hex = if (i + 2 < s.length) s.substring(i + 1, i + 3) else return s
                    val v = hex.toIntOrNull(16)?.takeIf { hex[0] != '+' && hex[0] != '-' } ?: return s
                    out.write(v); i += 3
                }
                else -> { val cp = s.codePointAt(i); out.write(String(Character.toChars(cp)).toByteArray(Charsets.UTF_8)); i += Character.charCount(cp) }
            }
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    private fun httpVersion(protocol: String?): String = when (protocol?.lowercase()) {
        null, "" -> "HTTP/1.1"
        "h2", "h2_prior_knowledge" -> "HTTP/2"
        "h3", "quic" -> "HTTP/3"
        else -> protocol.uppercase()
    }

    private fun iso(ms: Long) = Clock.iso(ms)

}
