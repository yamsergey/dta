package io.yamsergey.dta.protocol.data

import io.yamsergey.dta.protocol.network.FingerprintKey
import io.yamsergey.dta.protocol.network.Redactor
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Feature 074 (B3): field values for agents follow 072 — every string and primitive value masked by value, `[redacted len=N #fp12]`. */
class ValueRedactionTest {
    private val mask = Regex("""\[redacted len=(\d+) #([0-9a-f]{12})]""")

    @BeforeTest fun key() { Redactor.use(FingerprintKey(ByteArray(32) { it.toByte() })) }
    @AfterTest fun unkey() { Redactor.use(null) }

    private fun field(name: String, value: kotlinx.serialization.json.JsonElement?, type: String = "java.lang.String", length: Int? = null, static: Boolean = false) =
        HeapField(name, "com.x.Session", type, static, value, length)

    private fun fields(vararg f: HeapField) = HeapFields(7, "com.x.Session", f.toList())

    @Test fun everyStringAndPrimitiveIsMaskedByValueNotByName() {
        val (r, info) = ValueRedaction.heapFields(fields(
            field("title", JsonPrimitive("Home")),
            field("MODE_PRIVATE", JsonPrimitive(0), type = "int", static = true),
            field("enabled", JsonPrimitive(true), type = "boolean"),
        ))
        r.fields.forEach { f ->
            val v = (f.value as JsonPrimitive).content
            assertTrue(mask.matches(v), "${f.name} -> $v")
        }
        assertEquals("[redacted len=4 #", (r.fields[0].value as JsonPrimitive).content.substringBefore("#") + "#")
        assertEquals(3, info.masked.size)
        assertTrue(info.applied)
    }

    /** D-265 (077 R10): what the listing of masked places leaves out is stated in the redaction statement, not only in the notes. */
    @Test fun theMaskedPlacesNotListedAreCountedInTheStatement() {
        val many = (0 until 300).map { field("[$it]", JsonPrimitive("v$it")) }.toTypedArray()
        val (r, info) = ValueRedaction.heapFields(fields(*many))
        assertEquals(200, info.masked.size)
        assertTrue(info.withheld.any { "100 more masked values" in it }, info.withheld.toString())
        assertTrue(r.notes.any { "100 more masked values" in it })
    }

    @Test fun namesTypesStaticAndLengthsStayReadable() {
        val (r, _) = ValueRedaction.heapFields(fields(field("title", JsonPrimitive("Home"), length = 4, static = true)))
        assertEquals("title", r.fields[0].name)
        assertEquals("java.lang.String", r.fields[0].type)
        assertEquals(4, r.fields[0].length)
        assertTrue(r.fields[0].static)
    }

    @Test fun nullsAndMissingValuesStayAndAreNotListed() {
        val (r, info) = ValueRedaction.heapFields(fields(field("a", JsonNull), field("b", null, length = 8)))
        assertEquals(JsonNull, r.fields[0].value)
        assertNull(r.fields[1].value)
        assertEquals(8, r.fields[1].length)
        assertTrue(info.masked.isEmpty())
    }

    @Test fun nestedValuesAreMaskedLeafByLeafAndKeysStay() {
        val v = JsonObject(mapOf("user" to JsonPrimitive("ann"), "tags" to JsonArray(listOf(JsonPrimitive("x"), JsonNull)), "n" to JsonPrimitive(3)))
        val (r, info) = ValueRedaction.heapFields(fields(field("state", v, type = "com.x.State")))
        val o = r.fields[0].value as JsonObject
        assertEquals(setOf("user", "tags", "n"), o.keys)
        assertTrue(mask.matches((o["user"] as JsonPrimitive).content))
        assertEquals(JsonNull, (o["tags"] as JsonArray)[1])
        assertEquals(3, info.masked.size)
        assertTrue(info.masked.any { it.place.contains("state") && it.place.contains("user") })
    }

    @Test fun maskIsKeyedAndStableAcrossFields() {
        val (r, info) = ValueRedaction.heapFields(fields(field("a", JsonPrimitive("same")), field("b", JsonPrimitive("same")), field("c", JsonPrimitive("other"))))
        val v = r.fields.map { (it.value as JsonPrimitive).content }
        assertEquals(v[0], v[1])
        assertTrue(v[0] != v[2])
        assertEquals(Redactor.mask("same"), v[0])
        assertEquals(4, info.masked[0].length)
        assertEquals(mask.find(v[0])!!.groupValues[2], info.masked[0].fingerprint)
    }

    @Test fun veryManyMaskedPlacesAreCappedAndSaid() {
        val big = JsonArray((1..500).map { JsonPrimitive("v$it") })
        val (r, info) = ValueRedaction.heapFields(fields(field("items", big, type = "java.util.List")))
        assertEquals(ValueRedaction.MAX_LISTED, info.masked.size)
        assertTrue(r.notes.any { it.contains("${500 - ValueRedaction.MAX_LISTED} more") }, r.notes.toString())
    }

    /** 078 FR-003: a map's key is an app value too. */
    @Test fun aMapsKeyIsMaskedAsItsValue() {
        val e = field("[0]", JsonPrimitive("same")).copy(key = field("key", JsonPrimitive("same"), length = 4))
        val (r, info) = ValueRedaction.heapFields(fields(e))
        val f = r.fields.single()
        assertEquals(f.value, f.key!!.value, "one value, one fingerprint")
        assertTrue("same" !in f.key!!.value.toString(), f.key.toString())
        assertEquals(4, f.key!!.length)
        assertEquals(2, info.masked.size)
    }

    /** 078: a page of elements can hold a thousand values; a place for each took the room of the elements themselves (35 entries of a map in an answer). */
    @Test fun aPageOfElementsListsTwentyPlacesAndCountsTheRest() {
        val many = (0 until 300).map { field("[$it]", JsonPrimitive("v$it")) }.toTypedArray()
        val (_, info) = ValueRedaction.heapFields(fields(*many).copy(elements = 300, offset = 0))
        assertEquals(20, info.masked.size)
        assertTrue(info.withheld.any { "280 more masked values" in it }, info.withheld.toString())
    }

    /** D-378: a function or a reference is no value of the app: the mask goes by its kind or its marked place, never by the text. */
    @Test fun aNonValueIsNotMaskedAndAStringThatReadsTheSameIs() {
        val arrow = JsonPrimitive("→ function")
        fun property(path: String, kind: String, value: kotlinx.serialization.json.JsonElement, marks: List<List<String>>? = null) =
            PropertyInfo(path, kind, "t", value, false, nonValues = marks)
        val state = JsonObject(mapOf("onPick" to arrow, "title" to arrow, "all" to JsonArray(listOf(arrow))))
        val list = ViewModelList(listOf(ViewModelInfo("vm1", "com.x.Vm", properties = listOf(
            property("repo", "reference", JsonPrimitive("com.x.Repo")),
            property("onPick", "reference", arrow),
            property("state", "stateflow", state, listOf(listOf("onPick"), listOf("all", "0"))),
            property("callback", "stateflow", arrow, listOf(emptyList())),
            property("title", "field", arrow),
        ))))
        val (r, info) = ValueRedaction.viewModels(list)
        val p = r.viewModels.single().properties.associateBy { it.path }
        assertEquals(JsonPrimitive("com.x.Repo"), p.getValue("repo").value)
        assertEquals(arrow, p.getValue("onPick").value)
        assertEquals(arrow, p.getValue("callback").value)
        assertTrue(mask.matches((p.getValue("title").value as JsonPrimitive).content))
        val shown = p.getValue("state").value as JsonObject
        assertEquals(arrow, shown["onPick"])
        assertEquals(arrow, (shown["all"] as JsonArray).single())
        assertTrue(mask.matches((shown["title"] as JsonPrimitive).content))
        assertEquals(2, info.masked.size)
        assertEquals(listOf(listOf("onPick"), listOf("all", "0")), p.getValue("state").nonValues, "the marks go on to whoever draws the value")

        val (part, _) = ValueRedaction.viewModelPart(ViewModelPart("vm1/state", "state", "t", "stateflow", "x", value = state, nonValues = listOf(listOf("onPick"))))
        assertEquals(arrow, (part.value as JsonObject)["onPick"])
        assertTrue(mask.matches(((part.value as JsonObject)["title"] as JsonPrimitive).content))
        assertEquals(listOf(listOf("onPick")), part.nonValues)

        val (heap, _) = ValueRedaction.heapFields(fields(field("onPick", arrow).copy(nonValues = listOf(emptyList())), field("title", arrow)))
        assertEquals(arrow, heap.fields[0].value)
        assertTrue(mask.matches((heap.fields[1].value as JsonPrimitive).content))
    }
}
