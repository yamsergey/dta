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
}
