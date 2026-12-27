package io.yamsergey.dta.sidekick.runtime

import io.yamsergey.dta.protocol.data.HeapField
import io.yamsergey.dta.protocol.data.HeapFields
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import java.lang.reflect.Modifier

/** Feature 074 (B2): class names as the histogram shows them, back to classes. */
internal object HeapClassNames {
    private val primitives = mapOf(
        "int" to Int::class.javaPrimitiveType!!, "long" to Long::class.javaPrimitiveType!!, "short" to Short::class.javaPrimitiveType!!,
        "byte" to Byte::class.javaPrimitiveType!!, "char" to Char::class.javaPrimitiveType!!, "boolean" to Boolean::class.javaPrimitiveType!!,
        "float" to Float::class.javaPrimitiveType!!, "double" to Double::class.javaPrimitiveType!!,
    )

    /** `byte[]`, `java.lang.String[][]`, `com.x.Foo$Bar`; looked up in [loader], then the platform's; null when no such class is loaded. */
    fun resolve(name: String, loader: ClassLoader?): Class<*>? {
        var base = name.trim()
        var dims = 0
        while (base.endsWith("[]")) { base = base.removeSuffix("[]"); dims++ }
        var cls: Class<*> = primitives[base] ?: (load(base, loader) ?: load(base, null) ?: return null)
        repeat(dims) { cls = java.lang.reflect.Array.newInstance(cls, 0).javaClass }
        return cls
    }

    private fun load(name: String, loader: ClassLoader?): Class<*>? = try {
        Class.forName(name, false, loader)
    } catch (_: ClassNotFoundException) { null } catch (_: LinkageError) { null }
}

/** Feature 074 (B2): the ids of a class's instances, in id order, paged. */
internal object HeapInstancePaging {
    fun page(ids: LongArray, offset: Int, limit: Int): List<Long> = ids.sorted().drop(offset.coerceAtLeast(0)).take(limit.coerceAtLeast(0))
}

/** Feature 077 (R9): what an id that opens nothing means. Ids carry the process they were given in (the bits above 32). */
internal object HeapIds {
    fun epochOf(id: Long): Long = id ushr 32

    /** Why [id] opens nothing in the process whose ids carry [epoch]: it is from an earlier run, or its object was collected. */
    fun whyGone(id: Long, epoch: Long): String =
        if (epochOf(id) != epoch) "instance $id belongs to a process that has ended: the app restarted since the id was given; list the class again with runtime.heap.instances"
        else "instance $id was collected: its object is no longer alive (or the id was never given); list the class again with runtime.heap.instances"
}

/** Feature 074 (B2): one instance's fields by reflection, declared and inherited, statics marked; values only when asked. */
internal object HeapFieldReader {
    /** An array or a collection opens as its elements, this many at most (the note says how many there are). */
    const val ARRAY_ELEMENTS = 1000

    private class Draft(val name: String, val declaredIn: String, val type: String, val static: Boolean, val value: Any?, val readable: Boolean, val length: Int?, val key: Draft? = null)

    /** Strings and boxed primitives are values; everything else is a reference to an instance (FR-024). */
    private fun isReference(v: Any?) = v != null && !(v is CharSequence || v is Number || v is Boolean || v is Char || v is Enum<*>)

    private fun scalar(v: Any?): JsonElement = when (v) {
        null -> JsonNull
        is Boolean -> JsonPrimitive(v)
        is Number -> JsonPrimitive(v)
        is Enum<*> -> JsonPrimitive(v.name)
        else -> JsonPrimitive(v.toString())
    }

    private fun lengthOf(value: Any?): Int? = when (value) {
        is CharSequence -> value.length
        is Array<*> -> value.size
        is IntArray -> value.size; is LongArray -> value.size; is ByteArray -> value.size; is ShortArray -> value.size
        is CharArray -> value.size; is BooleanArray -> value.size; is FloatArray -> value.size; is DoubleArray -> value.size
        else -> null
    }

    /** 078: a collection as it is read: a map gives `Pair(key, value)`. */
    internal interface Source {
        fun size(): Int
        fun iterator(): Iterator<Any?>
    }

    internal class Elements(val total: Int, val from: Int, val items: List<Any?>)

    private const val ATTEMPTS = 3

    /** FR-005: whose `size()` and iterator DTA runs. Any other class's are the app's code (a lazy list may load from a database). */
    private val KNOWN = listOf("java.", "javax.", "kotlin.", "kotlinx.", "android.", "androidx.", "com.google.common.")

    private fun isCollection(obj: Any) = obj is Collection<*> || obj is Map<*, *>

    private fun sourceOf(obj: Any): Source = object : Source {
        override fun size() = if (obj is Map<*, *>) obj.size else (obj as Collection<*>).size
        override fun iterator(): Iterator<Any?> = if (obj is Map<*, *>) obj.entries.asSequence().map { it.key to it.value }.iterator() else (obj as Collection<*>).iterator()
    }

    /**
     * A page of [source], all from one attempt; null when the app's changes broke [ATTEMPTS] of them (FR-006). An attempt counts only
     * when the size stayed the same and the page is as long as the size says.
     */
    internal fun elements(source: Source, offset: Int, limit: Int): Elements? {
        repeat(ATTEMPTS) {
            try {
                val n = source.size()
                val from = offset.coerceIn(0, n)
                val want = minOf(n - from, limit.coerceIn(1, ARRAY_ELEMENTS))
                val items = ArrayList<Any?>(want)
                if (want > 0) {
                    val all = source.iterator()
                    var i = 0
                    while (items.size < want && all.hasNext()) { val x = all.next(); if (i++ >= from) items += x }
                }
                if (items.size == want && source.size() == n) return Elements(n, from, items)
            } catch (_: Exception) {
                // Changed while it was read (ConcurrentModificationException, an index past the end): again from the start.
            }
        }
        return null
    }

    /** [idsOf] gives the persistent id of each object (tagging it when it has none); null when the agent cannot. */
    fun read(obj: Any, instanceId: Long, values: Boolean, idsOf: (List<Any>) -> LongArray? = { null }): HeapFields = read(obj, instanceId, values, 0, ARRAY_ELEMENTS, false, idsOf)

    fun read(obj: Any, instanceId: Long, values: Boolean, offset: Int, limit: Int, idsOf: (List<Any>) -> LongArray?): HeapFields = read(obj, instanceId, values, offset, limit, false, idsOf)

    /** The same, an array or a collection shown from element [offset], [limit] of them at most; [internals]: a collection's own fields instead (078 FR-004). */
    fun read(obj: Any, instanceId: Long, values: Boolean, offset: Int, limit: Int, internals: Boolean, idsOf: (List<Any>) -> LongArray?): HeapFields {
        val notes = mutableListOf<String>()
        val drafts = mutableListOf<Draft>()
        var unreadable = 0
        var arrayElements: Int? = null
        var start = 0
        val known = KNOWN.any { obj.javaClass.name.startsWith(it) }
        val page = if (!internals && known && isCollection(obj)) elements(sourceOf(obj), offset, limit) else null
        if (obj.javaClass.isArray) {
            val n = java.lang.reflect.Array.getLength(obj)
            val from = offset.coerceIn(0, n)
            val shown = minOf(n, from + limit.coerceIn(1, ARRAY_ELEMENTS))
            arrayElements = n
            start = from
            val type = HeapRows.className(obj.javaClass.componentType!!)
            for (i in from until shown) {
                val v = java.lang.reflect.Array.get(obj, i)
                drafts += Draft("[$i]", HeapRows.className(obj.javaClass), type, false, v, true, lengthOf(v))
            }
            if (n > shown || from > 0) notes += "the array has $n elements; elements $from to ${shown - 1} are shown"
        } else if (page != null) {
            arrayElements = page.total
            start = page.from
            val owner = HeapRows.className(obj.javaClass)
            fun draft(name: String, v: Any?, key: Draft? = null) = Draft(name, owner, v?.let { HeapRows.className(it.javaClass) } ?: "null", false, v, true, lengthOf(v), key)
            page.items.forEachIndexed { i, x ->
                val name = "[${page.from + i}]"
                drafts += if (obj is Map<*, *>) (x as Pair<*, *>).let { (k, v) -> draft(name, v, draft("key", k)) } else draft(name, x)
            }
            val shown = if (page.items.isEmpty()) "none" else "${page.from} to ${page.from + page.items.size - 1}"
            notes += "the collection has ${page.total} elements, $shown shown; internals shows the object's own fields instead"
        } else {
            if (isCollection(obj) && !internals) notes +=
                if (known) "the collection kept changing while it was read ($ATTEMPTS attempts): its own fields are shown instead of its elements"
                else "a collection class of the app or of a library DTA does not know: reading its elements would run its own code, so its fields are shown"
            generateSequence<Class<*>>(obj.javaClass) { it.superclass }.takeWhile { it != Any::class.java }.forEach { cls ->
                val declared = try { cls.declaredFields } catch (e: Throwable) { notes += "fields of ${cls.name} cannot be listed (${e.javaClass.simpleName})"; emptyArray() }
                for (f in declared) {
                    if (f.isSynthetic && f.name.startsWith("$")) continue
                    val static = Modifier.isStatic(f.modifiers)
                    var value: Any? = null
                    var readable = true
                    try { f.isAccessible = true; value = f.get(if (static) null else obj) } catch (e: Throwable) { readable = false; unreadable++ }
                    drafts += Draft(f.name, cls.name, HeapRows.className(f.type), static, value, readable, if (readable) lengthOf(value) else null)
                }
            }
        }
        // One batch for every referenced object: ids are given (tagged) only for what is shown.
        val refs = if (values) drafts.flatMap { listOfNotNull(it.key, it) }.filter { it.readable && isReference(it.value) } else emptyList()
        val ids = if (refs.isEmpty()) null else idsOf(refs.map { it.value!! })
        val idOf = refs.indices.associate { refs[it] to ids?.getOrNull(it) }
        var cut = false
        fun shownAs(d: Draft): HeapField =
            when {
                !values || !d.readable -> HeapField(d.name, d.declaredIn, d.type, d.static, null, d.length)
                d in idOf && idOf[d] != null -> HeapField(d.name, d.declaredIn, d.type, d.static, null, d.length, ref = idOf[d], refClass = HeapRows.className(d.value!!.javaClass))
                isReference(d.value) -> {
                    val r = Values.renderCut(d.value, 3)
                    if (r.note != null) cut = true
                    // D-270: a copy has no object id to open, so the rest of a cut list cannot be read on; the answer says how many it has and why.
                    val left = r.lists.map { l -> io.yamsergey.dta.protocol.answers.OmittedItem(io.yamsergey.dta.protocol.answers.OmittedItem.ITEMS, count = l.total - l.shown, next = l.shown.toString(), list = (listOf(d.name) + l.path).joinToString(".")) }
                    HeapField(
                        d.name, d.declaredIn, d.type, d.static, r.json, d.length, omitted = left.takeIf { it.isNotEmpty() }, nonValues = r.nonValues.takeIf { it.isNotEmpty() },
                        how = left.takeIf { it.isNotEmpty() }?.let { "the first ${Values.ITEMS} items of each list are shown; this value is a copy (the DTA agent gave it no object id), so the rest cannot be read on: read the owner of the list through its own id when ids are available" },
                    )
                }
                else -> HeapField(d.name, d.declaredIn, d.type, d.static, scalar(d.value), d.length)
            }
        val out = drafts.map { d -> shownAs(d).let { f -> d.key?.let { f.copy(key = shownAs(it)) } ?: f } }
        if (refs.isNotEmpty() && ids == null) notes += "object ids are not available (the DTA agent cannot tag objects): object fields show a copy, not an id"
        if (unreadable > 0) notes += "$unreadable fields could not be read (runtime access restrictions); they show their name and type only"
        if (cut) notes += "long lists and maps show their first ${Values.ITEMS} items; objects nested deeper than 3 levels show their class"
        return HeapFields(instanceId, HeapRows.className(obj.javaClass), out, notes = notes, elements = arrayElements, offset = arrayElements?.let { start })
    }
}
