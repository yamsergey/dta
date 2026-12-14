package io.yamsergey.dta.mcp

import io.yamsergey.dta.client.DtaHome
import io.yamsergey.dta.protocol.ops.Selected
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** D-179: a body too large for the answer is written under the DTA home (`tmp/mcp-bodies`), never in java.io.tmpdir. */
class McpBodyFileLocationTest {
    @TempDir lateinit var home: File

    @Test
    fun `a body too large for the answer goes to a file under the DTA home`() {
        val written = mutableListOf<File>()
        val tools = McpTools(
            call = { _, params ->
                val out = (params["output"] as? JsonPrimitive)?.content
                if (out == null) Selected(null, JsonObject(mapOf("text" to JsonPrimitive("x".repeat(5_000)))))
                else { File(out).writeText("secret body"); written += File(out); Selected(null, JsonObject(mapOf("file" to JsonPrimitive(out)))) }
            },
            bound = ResultBound(maxBytes = 200),
            scratch = DtaHome(home).scratch,
        )
        val outcome = runBlocking { tools.invoke("network_body", Json.parseToJsonElement("""{"id":"r1:1","part":"response"}""") as JsonObject) }
        assertEquals(1, written.size, outcome.text)
        val file = written.single()
        val tmp = File(System.getProperty("java.io.tmpdir")).canonicalPath
        assertTrue(file.canonicalPath.startsWith(File(home, "tmp/mcp-bodies").canonicalPath + File.separator), file.path)
        assertTrue(!file.canonicalPath.startsWith(tmp) || home.canonicalPath.startsWith(tmp), "not in java.io.tmpdir: ${file.path}")
        assertTrue(file.exists(), "the agent can still read it after the call")
    }

    /** D-282 (077 FR-009): a body answered through the rewrite to a file records no bound hit; only a real cut does. */
    @Test
    fun `a body rewritten to a file records no bound hit`() {
        val hits = BoundHits()
        val tools = McpTools(
            call = { _, params ->
                val out = (params["output"] as? JsonPrimitive)?.content
                if (out == null) Selected(null, JsonObject(mapOf("text" to JsonPrimitive("x".repeat(5_000)))))
                else { File(out).writeText("body"); Selected(null, JsonObject(mapOf("file" to JsonPrimitive(out)))) }
            },
            bound = ResultBound(maxBytes = 200, hits = hits),
            hits = hits,
            scratch = DtaHome(home).scratch,
        )
        runBlocking { tools.invoke("network_body", Json.parseToJsonElement("""{"id":"r1:1","part":"response"}""") as JsonObject) }
        assertEquals(emptyMap(), hits.counts())
    }
}
