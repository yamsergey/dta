package io.yamsergey.dta.cli.format

import io.yamsergey.dta.mcp.BoundFixtures
import io.yamsergey.dta.protocol.ops.Catalog
import io.yamsergey.dta.protocol.ops.ClientKind
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 077 FR-010 / FR-008 (D-305): a terminal reads commands and flags. Every answer of every operation the bound tests drive, asked as the
 * command line asks (detailed, and concise where the operation has a form), prints no MCP tool name and no `name=value` form of a paging
 * or file parameter; and a statement the answer carries is printed once.
 */
class CliWordsGuardTest : BoundFixtures() {
    private val formatters = Formatters(Style.PLAIN)
    private val tools = Catalog.agentTools.map { it.toolName }.filter { '_' in it }
    private val forms = Regex("""\b(part|offset|limit|before|since|cursor|node|depth|output|form|fields|binding)=""")

    private fun asked(case: Case, form: String?): Pair<JsonElement, String> {
        val params = if (form == null) case.params else JsonObject(case.params + ("form" to JsonPrimitive(form)))
        val result = runBlocking { dispatcherWith(false).dispatch(case.op, params, ClientKind.CLI).result }
        return result to formatters.format(case.op, result)
    }

    private fun leaks(text: String) = tools.filter { it in text }.map { "tool name $it" } + forms.findAll(text).map { "form ${it.value}" }

    @TestFactory
    fun `the command line's text names commands and flags, never tools or name=value forms`(): List<DynamicTest> = cases.flatMap { case ->
        val withForm = Catalog.agentTools.first { it.name == case.op }.param("form") != null
        listOfNotNull(null, "concise".takeIf { withForm }).map { form ->
            DynamicTest.dynamicTest("${case.label} ${form ?: "default"}") {
                val (_, text) = asked(case, form)
                assertEquals(emptyList(), leaks(text), "${case.label}: MCP words in the terminal's text:\n${text.take(1500)}")
            }
        }
    }

    @TestFactory
    fun `a statement of the answer is printed once`(): List<DynamicTest> = cases.flatMap { case ->
        val withForm = Catalog.agentTools.first { it.name == case.op }.param("form") != null
        listOfNotNull(null, "concise".takeIf { withForm }).map { form ->
            DynamicTest.dynamicTest("${case.label} ${form ?: "default"} once") {
                val (result, text) = asked(case, form)
                val said = (result as? JsonObject)?.let { o -> listOf("note", "how").mapNotNull { k -> (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.content } }.orEmpty()
                said.forEach { s -> assertTrue(Regex(Regex.escape(s)).findAll(text).count() <= 1, "${case.label}: `$s` is printed more than once:\n${text.take(1500)}") }
            }
        }
    }
}
