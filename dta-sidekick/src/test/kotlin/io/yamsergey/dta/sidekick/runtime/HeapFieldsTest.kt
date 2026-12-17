package io.yamsergey.dta.sidekick.runtime

import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Feature 074 (B2): fields by reflection, values only when asked; class names from the histogram back to classes. */
class HeapFieldsTest {
    open class Base { val baseName: String = "base-value"; companion object { @JvmField val SHARED = "shared-value" } }
    class Sample : Base() {
        val label: String = "hello"
        val count: Int = 3
        val flag: Boolean = true
        val items: List<String> = listOf("a", "b")
        val bytes: ByteArray = ByteArray(5)
        val nothing: String? = null
    }

    private val given = mutableListOf<Any>()
    /** Ids as the agent would give them: one per object asked, counting up from 100. */
    private val ids: (List<Any>) -> LongArray? = { objs -> given.addAll(objs); LongArray(objs.size) { 100L + given.size - objs.size + it } }
    private fun read(values: Boolean) = HeapFieldReader.read(Sample(), instanceId = 11, values = values, idsOf = ids)

    @Test fun listsDeclaredAndInheritedFieldsWithDeclaringClass() {
        val f = read(values = false)
        assertEquals(11L, f.instance)
        assertEquals(Sample::class.java.name, f.className)
        val byName = f.fields.associateBy { it.name }
        assertEquals(Base::class.java.name, byName.getValue("baseName").declaredIn)
        assertEquals(Sample::class.java.name, byName.getValue("label").declaredIn)
        assertEquals("int", byName.getValue("count").type)
        assertTrue(byName.getValue("SHARED").static)
        assertFalse(byName.getValue("label").static)
    }

    @Test fun withoutValuesOnlyLengthsOfStringsAndArrays() {
        val byName = read(values = false).fields.associateBy { it.name }
        assertNull(byName.getValue("label").value)
        assertEquals(5, byName.getValue("label").length)
        assertEquals(5, byName.getValue("bytes").length)
        assertNull(byName.getValue("count").value)
        assertNull(byName.getValue("count").length)
        assertNull(byName.getValue("nothing").length)
        assertNull(byName.getValue("SHARED").value)
    }

    @Test fun withValuesStringsAndPrimitivesAreValues() {
        val byName = read(values = true).fields.associateBy { it.name }
        assertEquals(JsonPrimitive("hello"), byName.getValue("label").value)
        assertEquals(JsonPrimitive(3), byName.getValue("count").value)
        assertEquals(JsonPrimitive(true), byName.getValue("flag").value)
        assertEquals(JsonPrimitive("shared-value"), byName.getValue("SHARED").value)
        assertNull(byName.getValue("label").ref)
        assertEquals(kotlinx.serialization.json.JsonNull, byName.getValue("nothing").value)
        assertNull(byName.getValue("nothing").ref)
    }

    /** 077 E1 (FR-024): an object or array field is the referenced instance's id and class, not a copy of it. */
    @Test fun objectAndArrayFieldsAreReferences() {
        val byName = read(values = true).fields.associateBy { it.name }
        val items = byName.getValue("items")
        assertNull(items.value, "not a rendered copy")
        assertTrue(items.ref != null && items.ref!! >= 100L)
        assertEquals(HeapRows.className(Sample().items.javaClass), items.refClass)
        val bytes = byName.getValue("bytes")
        assertEquals("byte[]", bytes.refClass)
        assertTrue(bytes.ref != null && bytes.ref != items.ref)
        assertEquals(3, given.size, "one batch of the referenced objects: items, bytes and the static companion")
    }

    @Test fun withoutValuesNoObjectIsGivenAnId() {
        read(values = false)
        assertTrue(given.isEmpty())
    }

    @Test fun anEnumIsAValueLikeAString() {
        class Holder(val mode: java.util.concurrent.TimeUnit = java.util.concurrent.TimeUnit.SECONDS, val box: Long = 5L, val c: Char = 'x')
        val byName = HeapFieldReader.read(Holder(), 1, true, ids).fields.associateBy { it.name }
        assertEquals(JsonPrimitive("SECONDS"), byName.getValue("mode").value)
        assertEquals(JsonPrimitive(5), byName.getValue("box").value)
        assertEquals(JsonPrimitive("x"), byName.getValue("c").value)
    }

    @Test fun anArrayOpensAsItsElements() {
        val ints = HeapFieldReader.read(intArrayOf(1, 2, 3), 7, true, ids)
        assertEquals("int[]", ints.className)
        assertEquals(listOf("[0]", "[1]", "[2]"), ints.fields.map { it.name })
        assertEquals(listOf(JsonPrimitive(1), JsonPrimitive(2), JsonPrimitive(3)), ints.fields.map { it.value })
        val objs = HeapFieldReader.read(arrayOf<Any?>("a", Sample(), null), 8, true, ids)
        assertEquals(JsonPrimitive("a"), objs.fields[0].value)
        assertEquals(Sample::class.java.name, objs.fields[1].refClass)
        assertEquals(kotlinx.serialization.json.JsonNull, objs.fields[2].value)
        val big = HeapFieldReader.read(IntArray(5000), 9, true, ids)
        assertEquals(HeapFieldReader.ARRAY_ELEMENTS, big.fields.size)
        assertTrue(big.notes.any { "5000" in it }, big.notes.toString())
        // D-262: the array's size and where the page starts are fields of the answer; the next page reads on at an offset.
        assertEquals(5000, big.elements)
        val next = HeapFieldReader.read(IntArray(5000), 9, true, 1000, 200, ids)
        assertEquals(200, next.fields.size)
        assertEquals("[1000]", next.fields.first().name)
        assertEquals(1000, next.offset)
    }

    @Test fun withoutAnAgentToTagObjectsTheCopyStaysAndSaysSo() {
        val f = HeapFieldReader.read(Sample(), 11, true) { null }
        assertEquals("""["a","b"]""", f.fields.single { it.name == "items" }.value.toString())
        assertTrue(f.notes.any { "ids" in it }, f.notes.toString())
    }

    @Test fun anIdThatOpensNothingSaysWhy() {
        val epoch = 7L
        val mine = (epoch shl 32) + 5
        assertTrue("collected" in HeapIds.whyGone(mine, epoch), HeapIds.whyGone(mine, epoch))
        val old = (3L shl 32) + 5
        val why = HeapIds.whyGone(old, epoch)
        assertTrue("restart" in why && "process" in why, why)
        assertTrue("runtime.heap.instances" in why && "runtime.heap.instances" in HeapIds.whyGone(mine, epoch))
        assertEquals(epoch, HeapIds.epochOf(mine))
    }

    @Test fun arrayClassNamesResolve() {
        assertEquals(IntArray::class.java, HeapClassNames.resolve("int[]", null))
        assertEquals(Array<Array<String>>::class.java, HeapClassNames.resolve("java.lang.String[][]", null))
        assertEquals(String::class.java, HeapClassNames.resolve("java.lang.String", null))
        assertEquals(Map.Entry::class.java, HeapClassNames.resolve("java.util.Map\$Entry", null))
        assertNull(HeapClassNames.resolve("no.such.Clazz", null))
    }

    @Test fun pagesByIdOrder() {
        val tags = longArrayOf(30, 10, 20, 40)
        assertEquals(listOf(10L, 20L), HeapInstancePaging.page(tags, offset = 0, limit = 2))
        assertEquals(listOf(30L, 40L), HeapInstancePaging.page(tags, offset = 2, limit = 5))
        assertEquals(emptyList(), HeapInstancePaging.page(tags, offset = 9, limit = 5))
    }

    // ---- 078: a collection opens as its elements ----

    private fun open(c: Any, offset: Int = 0, limit: Int = 1000, values: Boolean = true, internals: Boolean = false) = HeapFieldReader.read(c, 5, values, offset, limit, internals, ids)

    @Test fun aListOpensAsItsElementsInPages() {
        val list = ArrayList((0 until 2500).map { "item $it" })
        val first = open(list)
        assertEquals(2500, first.elements)
        assertEquals(0, first.offset)
        assertEquals((0 until 1000).map { "[$it]" }, first.fields.map { it.name })
        assertEquals(JsonPrimitive("item 999"), first.fields.last().value)
        assertEquals("java.lang.String", first.fields.first().type)
        assertTrue(first.notes.any { "2500" in it && "internals" in it }, first.notes.toString())
        val all = (0 until 3).flatMap { open(list, it * 1000).fields }
        assertEquals(list, all.map { (it.value as JsonPrimitive).content }, "page by page: every element once, in order")
        assertEquals(listOf("[2000]", "[2001]"), open(java.util.LinkedList(list), 2000, 2).fields.map { it.name })
    }

    @Test fun objectsInAListAreReferences() {
        val f = open(listOf(Sample(), null, "a")).fields
        assertEquals(Sample::class.java.name, f[0].refClass)
        assertTrue(f[0].ref != null && f[0].value == null)
        assertEquals(kotlinx.serialization.json.JsonNull, f[1].value)
        assertEquals("null", f[1].type)
        assertEquals(JsonPrimitive("a"), f[2].value)
    }

    @Test fun aMapOpensAsItsEntriesWithTheirKeys() {
        val key = Sample()
        val map = linkedMapOf<Any?, Any?>("token" to "value-1", 7 to Sample(), key to null, null to 1)
        val f = open(map)
        assertEquals(4, f.elements)
        assertEquals(listOf("[0]", "[1]", "[2]", "[3]"), f.fields.map { it.name })
        assertEquals(JsonPrimitive("token"), f.fields[0].key!!.value)
        assertEquals(5, f.fields[0].key!!.length)
        assertEquals(JsonPrimitive("value-1"), f.fields[0].value)
        assertEquals(JsonPrimitive(7), f.fields[1].key!!.value)
        assertEquals(Sample::class.java.name, f.fields[1].refClass)
        val k = f.fields[2].key!!
        assertEquals(Sample::class.java.name, k.refClass)
        assertTrue(key === given[(k.ref!! - 100).toInt()], "the key's id is the key object's")
        assertEquals(kotlinx.serialization.json.JsonNull, f.fields[3].key!!.value)
        assertEquals(listOf("[2]"), open(map, 2, 1).fields.map { it.name })
        val set = open(linkedSetOf("a", "b"))
        assertEquals(listOf(JsonPrimitive("a"), JsonPrimitive("b")), set.fields.map { it.value })
        assertNull(set.fields[0].key)
    }

    @Test fun anEmptyCollectionAndAnOffsetPastTheEndSayTheTotal() {
        val none = open(ArrayList<String>())
        assertEquals(0, none.elements); assertTrue(none.fields.isEmpty())
        val past = open(arrayListOf(1, 2), offset = 9)
        assertEquals(2, past.elements); assertEquals(2, past.offset); assertTrue(past.fields.isEmpty())
    }

    @Test fun withoutValuesACollectionShowsClassesAndLengthsOnly() {
        val f = open(linkedMapOf("secret" to "abc", "k" to Sample()), values = false)
        assertEquals(listOf("java.lang.String", Sample::class.java.name), f.fields.map { it.type })
        assertEquals(3, f.fields[0].length)
        assertTrue(f.fields.all { it.value == null && it.ref == null && it.key!!.value == null && it.key!!.ref == null })
        assertEquals(6, f.fields[0].key!!.length)
        assertTrue(given.isEmpty())
    }

    @Test fun internalsShowTheObjectsOwnFields() {
        val f = open(arrayListOf("a"), internals = true)
        assertNull(f.elements)
        assertTrue(f.fields.none { it.name.startsWith("[") })
    }

    /** FR-005: the size and the iterator of a class DTA does not know are the app's code. */
    class LazyList : AbstractList<String>() {
        var ran = 0
        override val size: Int get() { ran++; return 3 }
        override fun get(index: Int): String { ran++; return "x" }
    }

    @Test fun theAppsOwnCollectionCodeIsNotRun() {
        val lazy = LazyList()
        val f = open(lazy)
        assertNull(f.elements)
        assertTrue(f.fields.any { it.name == "ran" })
        assertEquals(JsonPrimitive(0), f.fields.single { it.name == "ran" }.value)
        assertTrue(f.notes.any { "own code" in it }, f.notes.toString())
    }

    /** FR-006: the app changes the list between two elements of a page. */
    @Test fun aListChangedWhileReadIsReadAgainAndThenShowsItsFields() {
        fun changing(times: Int) = object : HeapFieldReader.Source {
            var opened = 0
            override fun size() = 3
            override fun iterator(): Iterator<Any?> = iterator { opened++; yield("old"); if (opened <= times) throw ConcurrentModificationException(); yield("b"); yield("c") }
        }
        val twice = HeapFieldReader.elements(changing(2), 0, 1000)!!
        assertEquals(listOf<Any?>("old", "b", "c"), twice.items)
        assertNull(HeapFieldReader.elements(changing(3), 0, 1000), "three attempts in all")
    }
}
