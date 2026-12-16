package io.yamsergey.dta.daemon.answers

import io.yamsergey.dta.protocol.answers.AnswerFit
import io.yamsergey.dta.protocol.answers.OmittedItem
import io.yamsergey.dta.protocol.rpc.DtaJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * D-290 (constitution X): a ViewModel property holds a list of its own (`value`, a page of the app's list). When one property's page is
 * over the budget the answer is not dropped whole: the list is cut inside the property to the most items that keep the answer within the
 * budget, and the property's own statement (`omitted`, with `part` and the `next` offset) says what is left, once, with one cursor.
 */
object PropertyCut {
    private fun size(e: JsonElement) = DtaJson.encodeToString(JsonElement.serializer(), e).toByteArray(Charsets.UTF_8).size

    private fun text(e: JsonElement?) = (e as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** The part that opens the property: its own, the one its own statement names, or the owner's part and its name. */
    private fun partOf(o: JsonObject, owner: String?): String? = text(o["part"])
        ?: (o["omitted"] as? JsonArray)?.firstNotNullOfOrNull { text((it as? JsonObject)?.get("part")) }
        ?: owner?.let { ow -> (text(o["name"]) ?: text(o["path"]))?.let { "$ow/$it" } }

    private fun carries(o: JsonObject, owner: String?) = (o["value"] as? JsonArray) != null && partOf(o, owner) != null

    /** Every property object of the answer: an opened ViewModel's `children`, a listing's `viewModels[].properties`. */
    private fun mapProps(answer: JsonObject, f: (JsonObject, String?) -> JsonObject): JsonObject {
        var out = answer
        (answer["children"] as? JsonArray)?.let { cs -> out = JsonObject(out + ("children" to JsonArray(cs.map { (it as? JsonObject)?.let { o -> f(o, text(answer["part"])) } ?: it }))) }
        (answer["viewModels"] as? JsonArray)?.let { vms ->
            out = JsonObject(out + ("viewModels" to JsonArray(vms.map { vm ->
                val o = vm as? JsonObject ?: return@map vm
                val props = o["properties"] as? JsonArray ?: return@map vm
                JsonObject(o + ("properties" to JsonArray(props.map { (it as? JsonObject)?.let { p -> f(p, text(o["id"])) } ?: it })))
            })))
        }
        return out
    }

    private fun longest(answer: JsonObject): Int {
        var most = 0
        mapProps(answer) { o, ow -> if (carries(o, ow)) most = maxOf(most, (o["value"] as JsonArray).size); o }
        return most
    }

    private fun cut(o: JsonObject, n: Int, owner: String?): JsonObject {
        if (!carries(o, owner)) return o
        val value = o["value"] as JsonArray
        if (value.size <= n) return o
        val gone = value.size - n
        val part = partOf(o, owner)!!
        val said = (o["omitted"] as? JsonArray).orEmpty().map { DtaJson.decodeFromJsonElement(OmittedItem.serializer(), it) }
        val own = said.firstOrNull { it.kind == OmittedItem.ITEMS && it.part == part }
        val merged = if (own != null) said.map { if (it === own) it.copy(count = (it.count ?: 0) + gone, next = ((it.next?.toIntOrNull() ?: value.size) - gone).toString()) else it }
        else said + OmittedItem(OmittedItem.ITEMS, count = gone, next = n.toString(), part = part, list = (o["name"] as? JsonPrimitive)?.content ?: (o["path"] as? JsonPrimitive)?.content)
        return JsonObject(o + ("value" to JsonArray(value.take(n))) + ("omitted" to JsonArray(merged.map { DtaJson.encodeToJsonElement(OmittedItem.serializer(), it) })))
    }

    /** [answer] with the longest property lists cut inside to fit [budget] (less the envelope); the answer itself when it fits or holds no such list. */
    fun fitInside(answer: JsonObject, budget: Int): JsonObject {
        val limit = budget - AnswerFit.ENVELOPE
        if (size(answer) <= limit) return answer
        val most = longest(answer)
        if (most <= 1) return answer
        var lo = 1
        var hi = most - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (size(mapProps(answer) { o, ow -> cut(o, mid, ow) }) <= limit) lo = mid else hi = mid - 1
        }
        return mapProps(answer) { o, ow -> cut(o, lo, ow) }
    }
}
