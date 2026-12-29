package io.yamsergey.dta.sidekick.runtime

import io.yamsergey.dta.protocol.answers.OmittedItem
import io.yamsergey.dta.protocol.data.PropertyInfo
import io.yamsergey.dta.protocol.data.ViewModelPart
import io.yamsergey.dta.protocol.rpc.InvalidParamsException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Feature 077 (R8): an app value as a short line and as parts. The listing gives each property one line ([short]) and the
 * `part` that opens it; an opened part gives its value to a depth, its children each with a part of their own, a list or
 * map by page and a text by window. A part is `<vmId>/<name>/<name>…`; a name is a property, a list index, a map key or a
 * field, with `/` and `%` escaped.
 */
internal object ValueParts {
    const val SHORT_MAX = 120
    const val DEFAULT_DEPTH = 2
    const val PAGE = 50

    /** A text opens in windows of this many characters unless a limit says otherwise. */
    const val TEXT_WINDOW = 2000

    /** Inside an opened value, lists and maps nested below the page show this many items; the child's part has the rest. */
    private const val NESTED_ITEMS = 20
    private const val NESTED_TEXT = 200

    /**
     * D-270: the statement for the lists and maps [lists] of a property whose value is shown with only the first page of each: of what (the part that
     * opens it), how many are left, the offset to read on at, and how. [property] is the path of the property below the ViewModel.
     */
    fun cutStatement(vmId: String, property: List<String>, lists: List<Values.CutList>): Pair<List<OmittedItem>, String?> {
        if (lists.isEmpty()) return emptyList<OmittedItem>() to null
        val omitted = lists.map { l ->
            val path = property + l.path
            OmittedItem(OmittedItem.ITEMS, count = l.total - l.shown, next = l.shown.toString(), part = part(vmId, path), list = path.joinToString("."))
        }
        // The agent's form; the daemon tells the command line's own (ViewModelHow).
        return omitted to io.yamsergey.dta.protocol.data.ViewModelHow.text(io.yamsergey.dta.protocol.ops.ClientKind.MCP, omitted)
    }

    /** The note of a value shown cut: that it is, and what can be set (the counts and the way on are in `omitted` and `how`); null when whole. */
    fun cutNote(property: String, rendered: Values.Rendered): String? =
        if (!rendered.cut) null else "shown cut${rendered.depthNote?.let { " ($it)" }.orEmpty()}: set a field inside it by path ($property.field), not the whole value"

    /** A one-line form; [hasValues] says it shows values (scalars), as opposed to types, counts and null. */
    data class Short(val text: String, val hasValues: Boolean)

    // ---- names and parts ----

    fun segment(name: String): String = name.replace("%", "%25").replace("/", "%2F")
    fun unsegment(segment: String): String = segment.replace("%2F", "/").replace("%25", "%")
    fun part(vmId: String, path: List<String>): String = (listOf(vmId) + path.map { segment(it) }).joinToString("/")
    fun split(part: String): List<String> = part.split('/').map { unsegment(it) }

    // ---- values ----

    /** A state holder (StateFlow, LiveData, Compose State) is its value for everything below. */
    fun unwrap(v: Any?): Any? {
        var x = Values.unwrapReadonly(v)
        repeat(4) { x = (x?.let { Values.holder(it) } ?: return x).second }
        return x
    }

    private fun isScalar(v: Any?) = v == null || v is CharSequence || v is Number || v is Boolean || v is Char || v is Enum<*>

    /** D-378: the mark of a property that is a function: the whole of it is no value of the app. Null for anything else. */
    fun marks(v: Any?): List<List<String>>? = if (Values.isFunction(v)) listOf(emptyList()) else null

    /** What every answer calls a value's type: a function is "function" by its kind, never the name of its class. */
    fun typeName(v: Any?): String = if (v == null) "null" else if (Values.isFunction(v)) "function" else v.javaClass.simpleName.ifEmpty { v.javaClass.name }

    private fun oneLine(s: String, max: Int): String {
        val flat = s.replace('\n', ' ').replace('\r', ' ')
        return if (flat.length <= max) flat else flat.take(max - 1) + "…"
    }

    /** One line, at most [SHORT_MAX] characters, never a cut of JSON. */
    fun short(value: Any?): Short {
        val v = unwrap(value)
        val s = when {
            v == null -> Short("null", false)
            v is CharSequence -> Short(v.toString(), true)
            isScalar(v) -> Short(v.toString(), true)
            v is Collection<*> -> Short(collectionName(v) + " (${v.size})", false)
            v is Map<*, *> -> Short("Map (${v.size})", false)
            v.javaClass.isArray -> Short("${v.javaClass.componentType.simpleName}[] (${java.lang.reflect.Array.getLength(v)})", false)
            v is android.os.Bundle -> Short("Bundle (${v.size()})", false)
            Values.isFunction(v) -> Short(Values.FUNCTION, false)
            Values.isReference(v) -> Short(typeName(v), false)
            else -> objectShort(v)
        }
        return Short(oneLine(s.text, SHORT_MAX), s.hasValues)
    }

    private fun collectionName(c: Collection<*>): String {
        val kind = when (c) { is List<*> -> "List"; is Set<*> -> "Set"; else -> "Collection" }
        val element = c.firstOrNull { it != null }?.let { typeName(it) }
        return if (element != null) "$kind<$element>" else kind
    }

    /** `Cart{items=List<Item> (12), coupon=null}`: scalar fields with their values, the rest by type and count. */
    private fun objectShort(v: Any): Short {
        val fields = childFields(v)
        if (fields.isEmpty()) return Short(runCatching { v.toString() }.getOrDefault(typeName(v)), true)
        var values = false
        val text = StringBuilder(typeName(v)).append('{')
        for ((i, f) in fields.withIndex()) {
            val x = runCatching { f.get(v) }.getOrNull()
            val inner = unwrap(x)
            val shown = when {
                inner == null -> "null"
                isScalar(inner) -> { values = true; oneLine(inner.toString(), 30) }
                Values.isFunction(inner) || inner is Collection<*> || inner is Map<*, *> || inner.javaClass.isArray -> short(inner).text
                else -> typeName(inner) + "{…}"
            }
            val piece = (if (i > 0) ", " else "") + f.name + "=" + shown
            if (text.length + piece.length + 1 > SHORT_MAX - 2) { text.append(", …"); break }
            text.append(piece)
        }
        return Short(text.append('}').toString(), values)
    }

    private fun childFields(v: Any): List<java.lang.reflect.Field> {
        val name = v.javaClass.name
        if (name.startsWith("java.") || name.startsWith("android.")) return emptyList()
        // A Pair or Triple is a data class: its fields are parts, and can be set, like any data class's.
        if (Values.copyMethod(v.javaClass) != null) return Values.constructorFields(v)
        return if (name.startsWith("kotlin.")) emptyList() else Values.orderedFields(v)
    }

    /** Whether the value has more than its short form shows: a part opens it. */
    fun openable(value: Any?): Boolean {
        val v = unwrap(value)
        return when {
            v == null -> false
            v is CharSequence -> v.length > SHORT_MAX - 20
            isScalar(v) -> false
            v is Collection<*> -> v.isNotEmpty()
            v is Map<*, *> -> v.isNotEmpty()
            v.javaClass.isArray -> java.lang.reflect.Array.getLength(v) > 0
            v is android.os.Bundle -> v.size() > 0
            Values.isReference(v) -> false
            else -> childFields(v).isNotEmpty()
        }
    }

    /** Concise form of one property: the line and the part that opens it. */
    fun concise(vmId: String, name: String, kind: String, value: Any?, path: List<String> = listOf(name), editable: Boolean = false, note: String? = null): PropertyInfo {
        val s = short(value)
        return PropertyInfo(
            path.joinToString("."), kind, typeName(unwrap(value)), null, editable, note,
            name = name, short = s.text, hasValues = s.hasValues, part = part(vmId, path).takeIf { openable(value) },
            nonValues = marks(unwrap(value)),
        )
    }

    // ---- children ----

    private class Kids(val total: Int, val items: List<Pair<String, Any?>>, val kind: String)

    /** The children of [v] in the window [offset], [limit]; null when [v] has none (a scalar, a reference). */
    private fun kids(v: Any?, offset: Int, limit: Int): Kids? {
        val x = unwrap(v) ?: return null
        return when {
            x is List<*> -> Kids(x.size, x.drop(offset).take(limit).mapIndexed { i, e -> (offset + i).toString() to e }, "item")
            x is Collection<*> -> Kids(x.size, x.asSequence().drop(offset).take(limit).mapIndexed { i, e -> (offset + i).toString() to e }.toList(), "item")
            x is Map<*, *> -> Kids(x.size, x.entries.asSequence().drop(offset).take(limit).map { it.key.toString() to it.value }.toList(), "item")
            x.javaClass.isArray -> {
                val n = java.lang.reflect.Array.getLength(x)
                Kids(n, (offset until minOf(n, offset + limit)).map { it.toString() to java.lang.reflect.Array.get(x, it) }, "item")
            }
            x is android.os.Bundle -> {
                val keys = x.keySet().toList()
                @Suppress("DEPRECATION")
                Kids(keys.size, keys.drop(offset).take(limit).map { it to x.get(it) }, "item")
            }
            isScalar(x) || Values.isReference(x) -> null
            else -> {
                val fields = childFields(x)
                if (fields.isEmpty()) null
                else Kids(fields.size, fields.drop(offset).take(limit).map { f -> f.name to runCatching { f.get(x) }.getOrNull() }, "field")
            }
        }
    }

    /** The value at [path] below [root], or why there is none (names what exists there). */
    fun resolve(root: Any?, path: List<String>): Any? {
        var current = root
        val walked = mutableListOf<String>()
        for (name in path) {
            val x = unwrap(current)
            // A list or array is read by index without listing it.
            val index = name.toIntOrNull()
            if (index != null && x is List<*> && index in x.indices) { current = x[index]; walked += name; continue }
            if (index != null && x != null && x.javaClass.isArray && index in 0 until java.lang.reflect.Array.getLength(x)) { current = java.lang.reflect.Array.get(x, index); walked += name; continue }
            val all = kids(x, 0, Int.MAX_VALUE)
            val hit = all?.items?.firstOrNull { it.first == name }
            if (hit == null) {
                val where = walked.joinToString("/").ifEmpty { "the root" }
                val has = all?.items?.map { it.first }?.take(12)?.joinToString(", ").orEmpty()
                throw InvalidParamsException("no '$name' in $where${if (has.isNotEmpty()) " (it has $has${if ((all?.total ?: 0) > 12) ", …" else ""})" else " (a ${typeName(x)} has no parts)"}; open the parent for its parts")
            }
            current = hit.second
            walked += name
        }
        return current
    }

    // ---- opening ----

    /**
     * [value] opened as part [part]: detailed. A text is a window of characters, a list, map or array a page, an object its
     * fields; [depth] levels of the value, the children each with their own part. [omitted] and [how] say what is left.
     */
    fun open(
        value: Any?, part: String, name: String, depth: Int, offset: Int, limit: Int, kind: String = "field", editable: Boolean = false, note: String? = null,
        /** The paths below the ViewModel that can be set one by one ([Values.settableFields]) and where this part is among them. */
        settable: Set<String> = emptySet(), at: String = name,
        /** The person's form (plugin, sidecar): what is inside a page's items is cut as a property's first page is, not as an agent's look. */
        detailed: Boolean = false,
    ): ViewModelPart {
        val bound = if (detailed) Bound(Values.ITEMS, Int.MAX_VALUE) else Bound(NESTED_ITEMS, NESTED_TEXT)
        val v = unwrap(value)
        val editable = editable || at in settable
        val s = short(v)
        val type = typeName(v)
        if (v is CharSequence) return openText(v, part, name, type, kind, s, offset, limit, editable, note)
        if (isScalar(v)) return ViewModelPart(part, name, type, kind, s.text, s.hasValues, value = render(v, 0), editable = editable, note = note)
        val page = kids(v, offset, limit)
            ?: return ViewModelPart(part, name, type, kind, s.text, s.hasValues, note = note ?: "nothing inside to open", nonValues = marks(v))
        val shown = page.items
        val children = shown.map { (childName, child) ->
            val childPart = "$part/${segment(childName)}"
            val c = concise("", childName, page.kind, child, listOf(childName), "$at.$childName" in settable).let { it.copy(path = pathOf(part, childName), part = if (openable(child)) childPart else null) }
            c
        }
        val levels = depth.coerceAtLeast(1)
        val inner = if (levels <= 1) null else levels - 1
        // The lists and maps inside the page's values that show only their first items: each named, with where to read on.
        val inside = mutableListOf<OmittedItem>()
        // Where the value holds a function or a reference's class instead of a value of the app ([ViewModelPart.nonValues]).
        val marks = mutableListOf<List<String>>()
        fun value(at: String, n: String, c: Any?) = if (inner == null) {
            if (Values.isReference(unwrap(c))) marks += listOf(at)
            JsonPrimitive(short(c).text)
        } else render(c, inner, bound, "$part/${segment(n)}", inside, listOf(at), marks)
        val json: JsonElement = when {
            v is Map<*, *> || (page.kind == "field") || v is android.os.Bundle -> JsonObject(shown.associate { (n, c) -> n to value(n, n, c) })
            else -> JsonArray(shown.mapIndexed { i, (n, c) -> value("$i", n, c) })
        }
        val left = page.total - (offset + shown.size)
        val omitted = if (left > 0) listOf(OmittedItem.items(left, (offset + shown.size).toString())) else emptyList()
        val how = listOfNotNull(
            "next page: part=$part offset=${offset + shown.size} limit=$limit".takeIf { left > 0 },
            inside.takeIf { it.isNotEmpty() }?.let { io.yamsergey.dta.protocol.data.ViewModelHow.text(io.yamsergey.dta.protocol.ops.ClientKind.MCP, it) },
        ).joinToString("; ").ifEmpty { null }
        val nested = levels > 1 && shown.any { (_, c) -> nestedCut(c, bound) }
        return ViewModelPart(
            part, name, type, kind, s.text, s.hasValues, json, children,
            offset = offset.takeIf { page.kind == "item" || it > 0 }, total = page.total, omitted = omitted + inside, how = how, editable = editable, nonValues = marks.takeIf { it.isNotEmpty() },
            note = note ?: ("lists and maps nested in the value show their first ${bound.items} items" +
                (if (bound.text < Int.MAX_VALUE) " and long texts their first ${bound.text} characters" else "") + "; open a child's part for the rest").takeIf { nested },
        )
    }

    private fun pathOf(part: String, child: String): String {
        val names = split(part).drop(1) + child
        return names.joinToString(".")
    }

    private fun openText(v: CharSequence, part: String, name: String, type: String, kind: String, s: Short, offset: Int, limit: Int, editable: Boolean, note: String?): ViewModelPart {
        val from = offset.coerceIn(0, v.length)
        val to = minOf(v.length, from + limit)
        val left = v.length - to
        val omitted = if (left > 0) listOf(OmittedItem.value(part, left)) else emptyList()
        val how = if (left > 0) "next window: part=$part offset=$to limit=$limit" else null
        return ViewModelPart(
            part, name, type, kind, s.text, s.hasValues, JsonPrimitive(v.subSequence(from, to).toString()),
            offset = from, total = v.length, omitted = omitted, how = how, editable = editable, note = note,
        )
    }

    /** What a level inside an opened value shows of a list or map and of a text. */
    private class Bound(val items: Int, val text: Int)

    private fun nestedCut(v: Any?, bound: Bound): Boolean {
        val x = unwrap(v)
        return (x is Collection<*> && x.size > bound.items) || (x is Map<*, *> && x.size > bound.items) || (x is CharSequence && x.length > bound.text)
    }

    /** [v] as JSON, [levels] more levels of containers; a deeper container is its short line. [cuts] hears of each list or map cut ([part] is [v]'s). */
    private fun render(v: Any?, levels: Int, bound: Bound = Bound(NESTED_ITEMS, NESTED_TEXT), part: String = "", cuts: MutableList<OmittedItem>? = null, at: List<String> = emptyList(), marks: MutableList<List<String>>? = null): JsonElement {
        val x = unwrap(v)
        fun line(x: Any): JsonElement {
            if (Values.isReference(x)) marks?.add(at)
            return JsonPrimitive(short(x).text)
        }
        return when {
            x == null -> JsonNull
            x is CharSequence -> JsonPrimitive(if (x.length > bound.text) x.substring(0, bound.text) + "…" else x.toString())
            x is Boolean -> JsonPrimitive(x)
            x is Number -> JsonPrimitive(x)
            x is Enum<*> -> JsonPrimitive(x.name)
            x is Char -> JsonPrimitive(x.toString())
            levels <= 0 -> line(x)
            else -> {
                val page = kids(x, 0, bound.items) ?: return line(x)
                val inner = page.items
                if (page.kind == "item" && page.total > inner.size) cuts?.add(
                    OmittedItem(OmittedItem.ITEMS, count = page.total - inner.size, next = inner.size.toString(), part = part, list = split(part).drop(1).joinToString(".")),
                )
                fun child(i: String, n: String, c: Any?) = render(c, levels - 1, bound, "$part/${segment(n)}", cuts, at + i, marks)
                if (x is Map<*, *> || page.kind == "field" || x is android.os.Bundle) JsonObject(inner.associate { (n, c) -> n to child(n, n, c) })
                else JsonArray(inner.mapIndexed { i, (n, c) -> child("$i", n, c) })
            }
        }
    }
}
