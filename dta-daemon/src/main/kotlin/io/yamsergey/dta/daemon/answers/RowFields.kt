package io.yamsergey.dta.daemon.answers

import io.yamsergey.dta.protocol.rpc.InvalidParamsException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * 077 FR-003, R13.5: `fields` keeps the listed fields of each item of a list in an answer, and always the item's ids. A field that is
 * none of the item's is refused naming the ones there are.
 */
object RowFields {
    fun names(vararg d: SerialDescriptor): List<String> = d.flatMap { x -> (0 until x.elementsCount).map { x.getElementName(it) } }.distinct()

    /** The refusal of a field that is none of [valid]; before anything is read. */
    fun check(fields: List<String>?, valid: List<String>, what: String) {
        if (fields == null) return
        val unknown = fields.filter { it !in valid }
        if (unknown.isNotEmpty()) throw InvalidParamsException("fields: ${unknown.joinToString { "'$it'" }} is not a field of $what; they are ${valid.joinToString()}")
    }

    /** One [item] (an object) with only [fields] and [ids]. */
    fun item(item: JsonElement, fields: List<String>, ids: Set<String>): JsonElement =
        if (item is JsonObject) JsonObject(item.filterKeys { it in ids || it in fields }) else item

    /** [page] with only [fields] (and [ids]) of each item of its list [key]; the page as it is when [fields] is null or the list is absent. */
    fun pick(page: JsonObject, key: String, fields: List<String>?, valid: List<String>, ids: Set<String>, what: String): JsonObject {
        if (fields == null) return page
        check(fields, valid, what)
        val list = page[key] as? JsonArray ?: return page
        return JsonObject(page + (key to JsonArray(list.map { item(it, fields, ids) })))
    }
}
