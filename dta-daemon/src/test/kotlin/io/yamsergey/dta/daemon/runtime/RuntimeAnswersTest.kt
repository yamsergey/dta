package io.yamsergey.dta.daemon.runtime

import io.yamsergey.dta.protocol.data.PropertyInfo
import io.yamsergey.dta.protocol.data.ViewModelInfo
import io.yamsergey.dta.protocol.data.ViewModelList
import io.yamsergey.dta.protocol.rpc.InvalidParamsException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** 077 D1: `fields` on the ViewModel listing (R13.5: the id always stays) and the listing as a file. */
class RuntimeAnswersTest {
    private val list = ViewModelList(
        (1..3).map { n ->
            ViewModelInfo(
                "id$n", "app.Vm$n", "vm-0$n", "activity Main",
                listOf(PropertyInfo("p", "field", "String", null, false, name = "p", short = "x", part = "id$n/p")),
            )
        },
    )

    @Test
    fun `fields keeps only the chosen ones and the id`() {
        val picked = RuntimeAnswers.viewModels(list, listOf("className", "properties"))
        val vms = picked["viewModels"]!!.jsonArray.map { it.jsonObject }
        assertEquals(3, vms.size)
        assertEquals(setOf("id", "className", "properties"), vms.flatMap { it.keys }.toSet())
        assertEquals("app.Vm2", vms[1]["className"]!!.let { (it as JsonPrimitive).content })
    }

    @Test
    fun `no fields keeps the whole listing`() {
        val whole = RuntimeAnswers.viewModels(list, null)
        assertEquals(setOf("id", "className", "key", "owner", "properties"), whole["viewModels"]!!.jsonArray.first().jsonObject.keys)
    }

    @Test
    fun `an unknown field is refused naming the ones there are`() {
        val e = assertFailsWith<InvalidParamsException> { RuntimeAnswers.viewModels(list, listOf("classname")) }
        assertTrue("classname" in e.message!! && "className" in e.message!! && "properties" in e.message!!, e.message)
    }

    @Test
    fun `a listing names nothing matched when it is empty, and what was searched`() {
        val none = RuntimeAnswers.viewModels(ViewModelList(emptyList()), null, filter = "QaNoSuchVm")
        assertTrue("QaNoSuchVm" in none["note"]!!.let { (it as JsonPrimitive).content } && "nothing matched" in (none["note"] as JsonPrimitive).content.lowercase(), none.toString())
        assertEquals(JsonArray(emptyList()), none["viewModels"])
    }

    @Test
    fun `file lines are one ViewModel each`() {
        val lines = RuntimeAnswers.fileItems(list).toList()
        assertEquals(3, lines.size)
        assertEquals("id1", (lines[0] as JsonObject)["id"]!!.let { (it as JsonPrimitive).content })
    }

    private val heap = io.yamsergey.dta.protocol.data.HeapInstancesAnswer(
        "x.Shape", 2, 0,
        listOf(io.yamsergey.dta.protocol.data.HeapInstance(4294967297, "x.Circle", 16, klass = "x.Circle"), io.yamsergey.dta.protocol.data.HeapInstance(4294967298, "x.Square", 16, klass = "x.Square")),
        "live",
    )

    @Test
    fun `heap instances keep the id whatever fields says, and refuse an unknown field`() {
        val picked = RuntimeAnswers.heapInstances(heap, listOf("class"))
        val items = picked["instances"]!!.jsonArray.map { it.jsonObject }
        assertEquals(setOf("id", "class"), items.flatMap { it.keys }.toSet())
        assertTrue("fields" in assertFailsWith<InvalidParamsException> { RuntimeAnswers.heapInstances(heap, listOf("nope")) }.message!!)
    }

    @Test
    fun `heap instances with nothing matching say what was asked for`() {
        val none = RuntimeAnswers.heapInstances(heap.copy(total = 0, instances = emptyList()), null)
        assertTrue("nothing matched" in (none["matched"] as JsonPrimitive).content.lowercase() && "x.Shape" in (none["matched"] as JsonPrimitive).content, none.toString())
    }

    /** D-305 (seen on the device in the sweep of the CLI's output): the empty answers say how to widen or loosen in the caller's words. */
    @Test
    fun `the notes of an empty listing and an empty instance list are in the caller's syntax`() {
        val cliList = RuntimeAnswers.viewModels(ViewModelList(emptyList()), null, filter = "QaNoSuchVm", syntax = io.yamsergey.dta.protocol.answers.Syntax.CLI)["note"]!!.let { (it as JsonPrimitive).content }
        assertTrue("`dta runtime viewmodels` without a filter" in cliList && "runtime.viewmodels" !in cliList, cliList)
        val cliHeap = (RuntimeAnswers.heapInstances(heap.copy(total = 0, instances = emptyList()), null, io.yamsergey.dta.protocol.answers.Syntax.CLI)["matched"] as JsonPrimitive).content
        assertTrue("--subclasses includes" in cliHeap && "subclasses=true" !in cliHeap, cliHeap)
        val mcpHeap = (RuntimeAnswers.heapInstances(heap.copy(total = 0, instances = emptyList()), null)["matched"] as JsonPrimitive).content
        assertTrue("subclasses=true includes" in mcpHeap, mcpHeap)
    }

    @Test
    fun `heap instances as a file are one instance a line`() {
        val dir = kotlin.io.path.createTempDirectory("heap-file").toFile()
        val answer = RuntimeAnswers.heapInstancesFile(io.yamsergey.dta.daemon.files.AnswerFile(), java.io.File(dir, "i.jsonl").path, JsonObject(emptyMap()), heap)
        val file = answer["file"]!!.jsonObject
        assertEquals(2, (file["items"] as JsonPrimitive).content.toInt())
        assertEquals(3, java.io.File(dir, "i.jsonl").readLines().size)
    }
}
