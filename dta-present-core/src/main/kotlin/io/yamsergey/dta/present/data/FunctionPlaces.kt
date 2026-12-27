package io.yamsergey.dta.present.data

import io.yamsergey.dta.present.network.DataTrees
import io.yamsergey.dta.protocol.data.PropertyInfo
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Where a property's value holds a function instead of a value of the app, as paths inside it (empty: the whole of it).
 * D-378: by the property's kind and the marks the app gives ([PropertyInfo.nonValues]), never by the text: a string of the
 * app may read "→ function" too. The marks name a reference's class as well; only a marked place that reads as a function
 * is drawn as one.
 */
object FunctionPlaces {
    fun of(p: PropertyInfo): List<List<String>> =
        if (p.kind == "reference") { if (p.type == "function") listOf(emptyList()) else emptyList() } else p.nonValues.orEmpty()

    /** Stands for a function while the JSON is printed: a private-use character, printed as it is. */
    private const val MARK = "\uE000function"

    /** [value] with the functions at [places] replaced by a stand-in that [unquoted] turns into the word after printing. */
    fun marked(value: JsonElement, places: List<List<String>>): JsonElement {
        if (places.isEmpty()) return value
        fun walk(v: JsonElement, at: List<String>): JsonElement = when {
            v is JsonObject -> JsonObject(v.mapValues { (k, x) -> walk(x, at + k) })
            v is JsonArray -> JsonArray(v.mapIndexed { i, x -> walk(x, at + "$i") })
            v is JsonPrimitive && v.isString && v.content == DataTrees.FUNCTION && at in places -> JsonPrimitive(MARK)
            else -> v
        }
        return walk(value, emptyList())
    }

    /** Printed JSON of a [marked] value as it reads: a function is no string, so it stands without quotes. Not JSON any more. */
    fun unquoted(printed: String): String = printed.replace("\"$MARK\"", DataTrees.FUNCTION)

    /** Where the functions of a [marked] value stand in its [unquoted] text: there the text is no JSON. */
    fun spans(printed: String): List<IntRange> {
        val quoted = "\"$MARK\""
        val shorter = quoted.length - DataTrees.FUNCTION.length
        return generateSequence(printed.indexOf(quoted)) { printed.indexOf(quoted, it + quoted.length) }.takeWhile { it >= 0 }
            .mapIndexed { i, at -> (at - i * shorter).let { it until it + DataTrees.FUNCTION.length } }.toList()
    }
}
