package io.yamsergey.dta.daemon.answers

import io.yamsergey.dta.protocol.answers.OmittedItem
import io.yamsergey.dta.protocol.rpc.DtaJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * D-268 (constitution X): one value larger than the answer's budget (a header value, a string field of a ViewModel) is shown as a window
 * of characters inside its item: the leading characters, its `total` length, an omitted `value` item whose `next` is the offset the next
 * window begins at, and a `how` naming the parameters that read it.
 */
object ValueWindows {
    /** Characters of a value shown inside a listing; a window read by `part` is [WINDOW] too unless `limit` says. */
    const val WINDOW = 2000
    const val MAX_WINDOW = 16 * 1024

    private fun omittedOf(answer: JsonObject): List<JsonElement> = (answer["omitted"] as? JsonArray)?.toList().orEmpty()

    private fun item(part: String, left: Int, next: Int) = DtaJson.encodeToJsonElement(OmittedItem.serializer(), OmittedItem(OmittedItem.VALUE, count = left, next = next.toString(), part = part))

    private fun with(answer: JsonObject, items: List<JsonElement>, how: List<String>): JsonObject {
        if (items.isEmpty()) return answer
        val said = (answer["how"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        return JsonObject(answer + ("omitted" to JsonArray(omittedOf(answer) + items)) + ("how" to JsonPrimitive((listOfNotNull(said) + how).joinToString("; "))))
    }

    private fun text(e: JsonElement?): String? = (e as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** An opened ViewModel part: a text `value`, and the `value` of each child, over [WINDOW] characters are windows. */
    fun viewModelPart(answer: JsonObject): JsonObject {
        val items = mutableListOf<JsonElement>()
        val how = mutableListOf<String>()
        var out = answer
        val part = text(answer["part"]).orEmpty()
        val base = (answer["offset"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0
        text(answer["value"])?.takeIf { it.length > WINDOW }?.let { whole ->
            out = JsonObject(out + ("value" to JsonPrimitive(whole.take(WINDOW))) + ("total" to (answer["total"] ?: JsonPrimitive(base + whole.length))))
            items += item(part, whole.length - WINDOW, base + WINDOW)
            how += "runtime.viewmodel shows the first $WINDOW of ${base + whole.length} characters of $part: read on with part=$part offset=${base + WINDOW} (limit sets the window)"
        }
        val children = answer["children"] as? JsonArray
        if (children != null && children.any { text((it as? JsonObject)?.get("value"))?.let { v -> v.length > WINDOW } == true }) {
            out = JsonObject(out + ("children" to JsonArray(children.map { c ->
                val o = c as? JsonObject ?: return@map c
                val v = text(o["value"])?.takeIf { it.length > WINDOW } ?: return@map c
                val childPart = text(o["part"]) ?: "$part/${text(o["name"]) ?: text(o["path"]).orEmpty()}"
                items += item(childPart, v.length - WINDOW, WINDOW)
                how += "$childPart shows the first $WINDOW of ${v.length} characters: runtime.viewmodel part=$childPart offset=$WINDOW reads on"
                JsonObject(o + ("value" to JsonPrimitive(v.take(WINDOW))) + ("part" to JsonPrimitive(childPart)) + ("total" to JsonPrimitive(v.length)))
            })))
        }
        return with(out, items, how)
    }

    /** An entry's headers: a value over [WINDOW] characters is a window with its `total` and `part` (`responseHeaders/<index>`). */
    fun entryHeaders(answer: JsonObject, id: String): JsonObject {
        val entry = answer["entry"] as? JsonObject ?: return answer
        val items = mutableListOf<JsonElement>()
        val how = mutableListOf<String>()
        var out = entry
        for (key in listOf("requestHeaders", "responseHeaders")) {
            val headers = entry[key] as? JsonArray ?: continue
            if (headers.none { text((it as? JsonObject)?.get("value"))?.let { v -> v.length > WINDOW } == true }) continue
            out = JsonObject(out + (key to JsonArray(headers.mapIndexed { i, h ->
                val o = h as? JsonObject ?: return@mapIndexed h
                val v = text(o["value"])?.takeIf { it.length > WINDOW } ?: return@mapIndexed h
                val part = "$key/$i"
                items += item(part, v.length - WINDOW, WINDOW)
                how += "network.entry shows the first $WINDOW of ${v.length} characters of ${text(o["name"])} ($part): read on with id=$id part=$part offset=$WINDOW (limit sets the window)"
                JsonObject(o + ("value" to JsonPrimitive(v.take(WINDOW))) + ("total" to JsonPrimitive(v.length)) + ("part" to JsonPrimitive(part)))
            })))
        }
        return with(JsonObject(answer + ("entry" to out)), items, how)
    }

    /** The window of the header [part] (`requestHeaders/3`): [offset], [limit] characters; the next offset when more is left. */
    fun headerWindow(answer: JsonObject, part: String, offset: Int, limit: Int?, id: String): JsonObject {
        val entry = answer["entry"] as? JsonObject ?: throw IllegalArgumentException("the entry has no headers")
        val key = part.substringBefore('/')
        val index = part.substringAfter('/', "").toIntOrNull()
        val header = (entry[key] as? JsonArray)?.getOrNull(index ?: -1) as? JsonObject
            ?: throw IllegalArgumentException("part $part is not a header of the entry (parts are requestHeaders/<n> and responseHeaders/<n>, given by network.entry id=$id)")
        val whole = text(header["value"]).orEmpty()
        if (offset < 0 || offset > whole.length) throw IllegalArgumentException("offset $offset is outside the ${whole.length} characters of $part")
        val n = (limit ?: WINDOW).coerceIn(1, MAX_WINDOW)
        val shown = whole.substring(offset, minOf(whole.length, offset + n))
        val next = offset + shown.length
        val base = buildJsonObject {
            put("part", part); put("name", text(header["name"]).orEmpty()); put("total", whole.length); put("offset", offset); put("value", shown)
        }
        return if (next >= whole.length) base
        else with(base, listOf(item(part, whole.length - next, next)), listOf("network.entry shows characters $offset to $next of ${whole.length} of $part: read on with id=$id part=$part offset=$next"))
    }
}
