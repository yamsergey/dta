package io.yamsergey.dta.sidekick.runtime

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.util.IdentityHashMap

/**
 * Feature 028 (research R2, R3): the app's values as JSON and back. Rendering is bounded (depth,
 * [ITEMS] items) and cuts cycles — [renderChecked] says when it cut (feature 030: never silently); conversion follows the current value's type; a field inside a data
 * class is changed by rebuilding each level with its `copy`.
 */
internal object Values {
    const val ITEMS = 200

    /** What a function value reads as: a non-value, in the family of a reference's "→ Class". */
    const val FUNCTION = "→ function"

    fun render(value: Any?, maxDepth: Int = 4): JsonElement = render(value, 0, maxDepth, IdentityHashMap(), Cuts(), emptyList())

    /** One list or map the render cut: where it is in the value, how many items it has, how many were shown (the page). */
    class CutList(val path: List<String>, val total: Int, val shown: Int)

    /** What a render left out: longer collections (each named), deeper levels. */
    class Cuts { var items = false; var depth = false; val lists = mutableListOf<CutList>(); val nonValues = mutableListOf<List<String>>() }

    /** A render with what it cut: the JSON, the note in plain words (null when whole) and every cut list or map. */
    class Rendered(val json: JsonElement, val note: String?, val lists: List<CutList>, val cut: Boolean = note != null, val depthNote: String? = null, val nonValues: List<List<String>> = emptyList())

    /** [value] as JSON and, when the JSON is not the whole value, what was cut (plain words); null when whole. */
    fun renderChecked(value: Any?, maxDepth: Int = 6): Pair<JsonElement, String?> = renderCut(value, maxDepth).let { it.json to it.note }

    /** D-270: as [renderChecked], with each cut list or map named (path, total, shown): the first [ITEMS] are a page, the rest is read on by offset. */
    fun renderCut(value: Any?, maxDepth: Int = 6): Rendered {
        val cuts = Cuts()
        val json = render(value, 0, maxDepth, IdentityHashMap(), cuts, emptyList())
        val depthNote = "objects nested deeper than $maxDepth levels show their class".takeIf { cuts.depth }
        val what = listOfNotNull("lists and maps over $ITEMS items show their first $ITEMS".takeIf { cuts.items }, depthNote)
        return Rendered(json, what.takeIf { it.isNotEmpty() }?.joinToString("; "), cuts.lists.toList(), cut = cuts.items || cuts.depth, depthNote = depthNote, nonValues = cuts.nonValues.toList())
    }

    private fun <T> List<T>.cut(c: Cuts, size: Int, path: List<String>): List<T> { if (size > ITEMS) { c.items = true; c.lists += CutList(path, size, ITEMS) }; return this }

    private fun render(v: Any?, depth: Int, max: Int, seen: IdentityHashMap<Any, Boolean>, c: Cuts, path: List<String>): JsonElement = when {
        v == null -> JsonNull
        v is String -> JsonPrimitive(v)
        v is Boolean -> JsonPrimitive(v)
        v is Number -> JsonPrimitive(v)
        v is Char -> JsonPrimitive(v.toString())
        v is Enum<*> -> JsonPrimitive(v.name)
        v is CharSequence -> JsonPrimitive(v.toString())
        isFunction(v) -> { c.nonValues += path; JsonPrimitive(FUNCTION) }
        depth >= max -> { c.depth = true; JsonPrimitive("${v.javaClass.simpleName}…") }
        seen.containsKey(v) -> JsonPrimitive("(cycle: ${v.javaClass.simpleName})")
        else -> {
            seen[v] = true
            try {
                when (v) {
                    is Map<*, *> -> JsonObject(v.entries.take(ITEMS).cut(c, v.size, path).associate { (k, x) -> k.toString() to render(x, depth + 1, max, seen, c, path + k.toString()) })
                    is Collection<*> -> JsonArray(v.take(ITEMS).cut(c, v.size, path).mapIndexed { i, it -> render(it, depth + 1, max, seen, c, path + i.toString()) })
                    is Iterable<*> -> JsonArray(v.take(ITEMS + 1).let { l -> l.take(ITEMS).cut(c, l.size, path) }.mapIndexed { i, it -> render(it, depth + 1, max, seen, c, path + i.toString()) })
                    is Array<*> -> JsonArray(v.take(ITEMS).cut(c, v.size, path).mapIndexed { i, it -> render(it, depth + 1, max, seen, c, path + i.toString()) })
                    is IntArray -> JsonArray(v.take(ITEMS).cut(c, v.size, path).map { JsonPrimitive(it) })
                    is LongArray -> JsonArray(v.take(ITEMS).cut(c, v.size, path).map { JsonPrimitive(it) })
                    is ByteArray -> JsonPrimitive("${v.size} bytes")
                    is android.os.Bundle -> JsonObject(v.keySet().associateWith { k -> @Suppress("DEPRECATION") render(v.get(k), depth + 1, max, seen, c, path + k) })
                    else -> holder(v)?.let { render(it.second, depth, max, seen, c, path) } ?: fields(v, depth, max, seen, c, path)
                }
            } finally {
                seen.remove(v)
            }
        }
    }

    /**
     * The paths below [prefix] that [with] can change one by one: the simple fields of [value] and of the data classes inside it. A list item,
     * a map entry and a field of a class without `copy` cannot be.
     */
    fun settableFields(value: Any?, prefix: String, depth: Int = 0): List<String> {
        if (value == null || depth >= SETTABLE_DEPTH) return emptyList()
        val copy = copyMethod(value.javaClass) ?: return emptyList()
        val fields = constructorFields(value)
        return fields.indices.flatMap { i ->
            val current = runCatching { fields[i].get(value) }.getOrNull()
            val path = "$prefix.${fields[i].name}"
            // As [convert] chooses it: the current value's type, else the declared one.
            if (isSimple(current?.javaClass ?: copy.parameterTypes[i])) listOf(path) else settableFields(current, path, depth + 1)
        }
    }

    private const val SETTABLE_DEPTH = 6

    private fun isSimple(type: Class<*>) = type == String::class.java || type.isEnum || type.kotlin.javaPrimitiveType.let { it == Int::class.java || it == Long::class.java || it == Double::class.java || it == Float::class.java || it == Boolean::class.java }

    /**
     * Whether [convert] can make a new value in the place of [current]: a simple value, a list or set, a data class (and
     * nothing at all, whose declared type it takes). A function, a map or any other object is not offered to be set.
     */
    fun takesNewValue(current: Any?): Boolean = current == null || isSimple(current.javaClass) || current is Enum<*> ||
        current is List<*> || current is Set<*> || copyMethod(current.javaClass) != null

    /** A StateFlow / LiveData / Compose State: its value (kind, value). */
    fun holder(v: Any): Pair<String, Any?>? {
        fun implements(name: String) = isA(v.javaClass, name)
        return when {
            implements("kotlinx.coroutines.flow.StateFlow") -> "stateflow" to valueOf(v)
            implements("androidx.lifecycle.LiveData") -> "livedata" to valueOf(v)
            implements("androidx.compose.runtime.State") -> "state" to valueOf(v)
            else -> null
        }
    }

    /** A holder's `getValue()`; the holder's class may not be public (a StateFlow's implementation is not), so access is opened. */
    private fun valueOf(v: Any): Any? = runCatching { v.javaClass.getMethod("getValue").apply { isAccessible = true }.invoke(v) }.getOrNull()

    /**
     * Feature 033: `asStateFlow()` / `asSharedFlow()` wrap the mutable flow in a read-only one; the
     * ViewModel's public `state` then is the same state as its `_state`. The wrapped flow, else [v].
     */
    fun unwrapReadonly(v: Any?): Any? {
        if (v == null) return null
        val name = v.javaClass.name
        if (name != "kotlinx.coroutines.flow.ReadonlyStateFlow" && name != "kotlinx.coroutines.flow.ReadonlySharedFlow") return v
        // The wrapped flow is the class delegate (`$$delegate_0`), which instanceFields leaves out.
        return v.javaClass.declaredFields.filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) }.firstNotNullOfOrNull { f ->
            runCatching { f.isAccessible = true; f.get(v) }.getOrNull()?.takeIf { isA(it.javaClass, "kotlinx.coroutines.flow.SharedFlow") }
        } ?: v
    }

    /**
     * Feature 033: an object the ViewModel uses rather than state it holds — a repository, a client,
     * a context: not a holder, not a value (text, number, enum, data class, collection, array) and
     * not a plain Java/Kotlin value type. Shown by its class, not serialized.
     */
    fun isReference(v: Any?): Boolean {
        if (isFunction(v)) return true
        if (v == null || v is CharSequence || v is Number || v is Boolean || v is Char || v is Enum<*>) return false
        if (v is Collection<*> || v is Map<*, *> || v.javaClass.isArray) return false
        if (holder(v) != null || copyMethod(v.javaClass) != null) return false
        val name = v.javaClass.name
        return !(name.startsWith("java.") || name.startsWith("kotlin."))
    }

    /**
     * A lambda or a function reference: a function type made by the compiler, Kotlin or Compose. A class of the app that
     * implements a function type and holds fields is a value with those fields; captures have `$` in their names.
     */
    fun isFunction(v: Any?): Boolean {
        if (v !is Function<*>) return false
        val type = v.javaClass
        return type.name.startsWith("kotlin.") || type.name.startsWith("androidx.compose.runtime.internal.ComposableLambda") ||
            generateSequence<Class<*>>(type.superclass) { it.superclass }.any { it.name in FUNCTION_BASES } || instanceFields(type).isEmpty()
    }

    private val FUNCTION_BASES = setOf(
        "kotlin.jvm.internal.Lambda", "kotlin.jvm.internal.CallableReference", "kotlin.jvm.internal.AdaptedFunctionReference",
        "kotlin.coroutines.jvm.internal.SuspendLambda", "kotlin.coroutines.jvm.internal.RestrictedSuspendLambda",
    )

    fun isA(type: Class<*>, name: String): Boolean {
        var c: Class<*>? = type
        while (c != null) {
            if (c.name == name || c.interfaces.any { isA(it, name) }) return true
            c = c.superclass
        }
        return false
    }

    private fun fields(v: Any, depth: Int, max: Int, seen: IdentityHashMap<Any, Boolean>, c: Cuts, path: List<String>): JsonElement {
        val fs = orderedFields(v)
        if (fs.isEmpty() || v.javaClass.name.startsWith("java.") || v.javaClass.name.startsWith("android.")) {
            val text = runCatching { v.toString() }.getOrDefault(v.javaClass.name)
            return JsonPrimitive(if (text.length > 200) text.take(200) + "…" else text)
        }
        return JsonObject(fs.take(ITEMS).cut(c, fs.size, path).associate { f -> f.name to render(runCatching { f.get(v) }.getOrNull(), depth + 1, max, seen, c, path + f.name) })
    }

    /**
     * The order every reading of an object's keys uses (first page, later pages, an opened part):
     * a data class's constructor order, else the fields as reflection gives them.
     */
    fun orderedFields(value: Any): List<Field> =
        if (copyMethod(value.javaClass) != null) constructorFields(value) else instanceFields(value.javaClass)

    /** Instance fields in declaration order, the class's own last-declared hierarchy first. */
    fun instanceFields(type: Class<*>): List<Field> =
        generateSequence(type) { it.superclass }.takeWhile { it != Any::class.java && !it.name.startsWith("java.") }
            .toList().reversed()
            .flatMap { c -> c.declaredFields.filter { !Modifier.isStatic(it.modifiers) && !it.isSynthetic && !it.name.contains('$') } }
            .onEach { runCatching { it.isAccessible = true } }

    /** [json] as a value of [current]'s type (or [declared] when current is null). */
    fun convert(json: JsonElement, current: Any?, declared: Class<*>): Any? {
        if (json is JsonNull) return null
        val type = current?.javaClass ?: declared
        val p = json as? JsonPrimitive
        fun fail(): Nothing = throw IllegalArgumentException("expected ${describe(type, current)}; got $json")
        return when {
            type == String::class.java -> p?.takeIf { it.isString }?.content ?: fail()
            type == Int::class.java || type == Int::class.javaObjectType -> p?.longOrNull?.toInt() ?: fail()
            type == Long::class.java || type == Long::class.javaObjectType -> p?.longOrNull ?: fail()
            type == Double::class.java || type == Double::class.javaObjectType -> p?.doubleOrNull ?: fail()
            type == Float::class.java || type == Float::class.javaObjectType -> p?.doubleOrNull?.toFloat() ?: fail()
            type == Boolean::class.java || type == Boolean::class.javaObjectType -> p?.booleanOrNull ?: fail()
            type.isEnum -> p?.content?.let { name -> type.enumConstants.firstOrNull { (it as Enum<*>).name == name } } ?: fail()
            List::class.java.isAssignableFrom(type) || Set::class.java.isAssignableFrom(type) -> {
                val arr = json as? JsonArray ?: fail()
                val sample = (current as? Collection<*>)?.firstOrNull()
                val items = arr.map { convert(it, sample, sample?.javaClass ?: String::class.java) }
                if (Set::class.java.isAssignableFrom(type)) items.toSet() else items
            }
            json is JsonObject && copyMethod(type) != null -> {
                var result: Any = current ?: fail()
                for ((k, v) in json) result = with(result, listOf(k), v)
                result
            }
            else -> throw IllegalArgumentException("${type.simpleName} values are not set from JSON by DTA; set a field inside it (path a.b)")
        }
    }

    private fun describe(type: Class<*>, current: Any?): String = when {
        type.isEnum -> "one of ${type.enumConstants.joinToString { (it as Enum<*>).name }}"
        else -> "a${if (type.simpleName.first().lowercaseChar() in "aeiou") "n" else ""} ${type.kotlinName()}"
    }

    private fun Class<*>.kotlinName() = when (this) {
        Int::class.javaObjectType, Int::class.java -> "Int"
        Long::class.javaObjectType, Long::class.java -> "Long"
        Boolean::class.javaObjectType, Boolean::class.java -> "Boolean"
        Double::class.javaObjectType, Double::class.java -> "Double"
        Float::class.javaObjectType, Float::class.java -> "Float"
        else -> simpleName
    }

    /** A Kotlin data class's `copy` (all properties), or null. */
    fun copyMethod(type: Class<*>) = type.methods.firstOrNull { m ->
        m.name == "copy" && !Modifier.isStatic(m.modifiers) && m.parameterTypes.size == instanceFields(type).size && m.returnType == type
    }

    /** The constructor order found once per class: the same on every page, and `toString` is not called again for each item. */
    private val constructorOrders = java.util.concurrent.ConcurrentHashMap<Class<*>, List<Field>>()

    /**
     * A data class's fields in constructor (= `copy`) order. The runtime may order declared
     * fields differently (ART does), so the order comes from the data class's generated
     * `toString` (`Name(a=…, b=…)`), else by matching `componentN()` values to fields.
     */
    fun constructorFields(value: Any): List<Field> {
        constructorOrders[value.javaClass]?.let { return it }
        val fields = instanceFields(value.javaClass)
        val byName = fields.associateBy { it.name }
        val names = topLevelNames(runCatching { value.toString() }.getOrDefault(""), value.javaClass.simpleName)
        if (names.size == fields.size && names.all { it in byName }) return names.map { byName.getValue(it) }.also { constructorOrders[value.javaClass] = it }
        val left = fields.toMutableList()
        // Kept for the class only when these values told every field apart.
        var sure = true
        val order = (1..fields.size).map { i ->
            val component = runCatching { value.javaClass.getMethod("component$i").invoke(value) }.getOrNull()
            val same = left.filter { f -> runCatching { f.get(value) }.getOrNull() == component }
            if (same.size != 1) sure = false
            val match = same.firstOrNull() ?: left.first()
            left.remove(match)
            match
        }
        if (sure) constructorOrders[value.javaClass] = order
        return order
    }

    private fun topLevelNames(text: String, simpleName: String): List<String> {
        if (!text.startsWith("$simpleName(") || !text.endsWith(")")) return emptyList()
        val body = text.substring(simpleName.length + 1, text.length - 1)
        val names = mutableListOf<String>()
        var depth = 0
        var start = 0
        for ((i, ch) in body.withIndex()) {
            when (ch) {
                '(', '[', '{' -> depth++
                ')', ']', '}' -> depth--
                ',' -> if (depth == 0) start = i + 1
                '=' -> if (depth == 0 && body.substring(start, i).trim().let { it.isNotEmpty() && it.all { c -> c.isLetterOrDigit() || c == '_' } }) {
                    names += body.substring(start, i).trim(); start = body.length
                }
            }
        }
        return names
    }

    /** [value] with the field at [path] set to [json], each data-class level rebuilt with `copy`. */
    fun with(value: Any, path: List<String>, json: JsonElement): Any {
        val type = value.javaClass
        val copy = copyMethod(type) ?: throw IllegalArgumentException("${type.simpleName} is not a data class: DTA cannot rebuild it to change ${path.first()}")
        val fields = constructorFields(value)
        val index = fields.indexOfFirst { it.name == path.first() }
        require(index >= 0) { "${type.simpleName} has no ${path.first()} (it has ${fields.joinToString { it.name }})" }
        val args = fields.map { it.get(value) }.toTypedArray()
        val current = args[index]
        args[index] = if (path.size == 1) convert(json, current, copy.parameterTypes[index])
        else with(current ?: throw IllegalArgumentException("${path.first()} is null: set it whole"), path.drop(1), json)
        return copy.invoke(value, *args)!!
    }
}
