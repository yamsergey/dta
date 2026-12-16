package io.yamsergey.dta.cli.format

import io.yamsergey.dta.cli.Cli
import io.yamsergey.dta.mcp.BoundFixtures
import io.yamsergey.dta.protocol.answers.Syntax
import io.yamsergey.dta.protocol.network.EntryHits
import io.yamsergey.dta.protocol.network.FindCollector
import io.yamsergey.dta.protocol.network.FindState
import io.yamsergey.dta.protocol.network.FoundEvent
import io.yamsergey.dta.protocol.network.FoundItem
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
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * D-305: a command a statement names is a command the real parser takes: its path is a command, its positional arguments are arguments,
 * every flag exists. Checked for every statement of every answer the bound tests drive, asked as the command line asks, and for the streamed
 * search's.
 */
class CliCommandsParseTest : BoundFixtures() {
    private fun statements(e: JsonElement): List<String> = when (e) {
        is JsonObject -> e.flatMap { (k, v) -> if (k in setOf("how", "note", "decodeNote") && v is JsonPrimitive && v.isString) listOf(v.content) else statements(v) }
        is JsonArray -> e.flatMap(::statements)
        else -> emptyList()
    }

    /** Parses [command] with the real parser, the runner stubbed: 0 when it is a command of the CLI with the arguments and flags given. */
    private fun parses(command: String): String? {
        val err = ByteArrayOutputStream()
        // The placeholders of a statement (<id>, <file>) stand for what the caller gives.
        val args = command.removePrefix("dta ").split(' ').map { it.replace(Regex("<[^>]+>"), "x") }.toTypedArray()
        val code = Cli(runner = { _, _, _ -> 0 }, mcp = { 0 }, out = PrintStream(ByteArrayOutputStream()), err = PrintStream(err)).run(args)
        // A command that names only its path (an operation, `dta network list`) lacks the arguments a call gives; what must hold is that the path
        // is a command and every flag and argument given exists and is where the parser takes it.
        val said = err.toString()
        val lacking = code != 0 && listOf("no such option", "no such subcommand", "unexpected extra argument").any { it in said }
        return if (!lacking) null else "exit $code: ${said.take(200)}"
    }

    private fun check(what: String, texts: List<String>): List<String> =
        texts.flatMap { Syntax.commands(it) }.mapNotNull { c -> parses(c)?.let { "$what: `$c` does not parse: $it" } }

    @TestFactory
    fun `every command a statement names parses with the real command line`(): List<DynamicTest> = cases.flatMap { case ->
        val withForm = Catalog.agentTools.first { it.name == case.op }.param("form") != null
        listOfNotNull(null, "concise".takeIf { withForm }).map { form ->
            DynamicTest.dynamicTest("${case.label} ${form ?: "default"}") {
                val params = if (form == null) case.params else JsonObject(case.params + ("form" to JsonPrimitive(form)))
                val result = runBlocking { dispatcherWith(false).dispatch(case.op, params, ClientKind.CLI).result }
                assertEquals(emptyList(), check(case.label, statements(result)))
            }
        }
    }

    @Test
    fun `the streamed search's statements are in the command line's words and parse`() {
        val collector = FindCollector()
        val entry = bigEntries.first()
        collector.take(FoundEvent("s", FindState.LIMIT, items = listOf(FoundItem(entry)), next = "r1-1:1"))
        val page = collector.json(null, buildJsonObject { put("url", "qa-none") }, Syntax.CLI)
        val said = statements(page)
        assertTrue(said.any { "--before r1-1:1" in it }, said.toString())
        assertTrue(said.none { "before=" in it }, said.toString())
        val none = FindCollector().also { it.take(FoundEvent("s", FindState.DONE)) }.json(null, buildJsonObject { put("url", "qa-none") }, Syntax.CLI)
        val note = statements(none).single()
        assertTrue("`dta network list` without the query" in note, note)
        assertEquals(emptyList(), check("streamed search", said + statements(none)))
    }

    @Test
    fun `a command is built from the catalog for every operation and every parameter`() {
        val misses = mutableListOf<String>()
        for (op in Catalog.agentTools) for (p in op.params) {
            val value = when (p.type) { io.yamsergey.dta.protocol.ops.ParamType.INT, io.yamsergey.dta.protocol.ops.ParamType.LONG -> "1"; io.yamsergey.dta.protocol.ops.ParamType.BOOLEAN -> "true"; else -> "x" }
            if (p.cliHidden || p.type == io.yamsergey.dta.protocol.ops.ParamType.BOOLEAN || p.type == io.yamsergey.dta.protocol.ops.ParamType.STRING_LIST || p.type == io.yamsergey.dta.protocol.ops.ParamType.STRING_MAP) continue
            val required = op.params.filter { it.required && it.positional && it.name != p.name }.map { it.name to "x" }
            val command = Syntax.commands(Syntax.CLI.command(op.name, *(required + (p.name to value)).toTypedArray())).single()
            parses(command)?.let { misses += "${op.name} ${p.name}: `$command`: $it" }
        }
        assertEquals(emptyList(), misses)
    }
}
