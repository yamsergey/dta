package io.yamsergey.dta.daemon.server

import io.yamsergey.dta.daemon.FIXTURE_PACKAGES
import io.yamsergey.dta.daemon.connection.ConnectionLostException
import io.yamsergey.dta.daemon.connection.RequestTimeoutException
import io.yamsergey.dta.protocol.ops.ClientErrorCodes
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** 079 edge case: an app frozen while a live read runs ends the read with the paused sentence, promptly, not by the request timeout. */
class PausedInFlightTest {
    private val fake = FakeOperations()
    private val dispatcher = OperationDispatcher(fake, Selector(fake::devices, fake::apps), pausedPollMs = 50)

    private fun text(pkg: String) = "$pkg is paused by Android in the background (cached). It resumes when the app is opened; network history is still answered from the copy."

    private fun layout(pkg: String) = runBlocking { dispatcher.dispatch("layout.tree", buildJsonObject { put("app", pkg) }, io.yamsergey.dta.protocol.ops.ClientKind.IDE) }

    @Test
    fun `a read that hangs while the app freezes fails with the paused text well before the timeout`() {
        for (pkg in FIXTURE_PACKAGES) {
            fake.pausedApps = emptySet()
            fake.layoutHook = { delay(60_000) }
            val started = System.currentTimeMillis()
            val failure = runBlocking {
                kotlin.concurrent.thread { Thread.sleep(200); fake.pausedApps = setOf(pkg) }
                withTimeout(10_000) { runCatching { dispatcher.dispatch("layout.tree", buildJsonObject { put("app", pkg) }, io.yamsergey.dta.protocol.ops.ClientKind.IDE) }.exceptionOrNull() }
            } as ClientException
            assertTrue(System.currentTimeMillis() - started < 5_000, "$pkg: promptly")
            assertEquals(ClientErrorCodes.NOT_AVAILABLE, failure.code)
            assertEquals(text(pkg), failure.message)
            assertEquals("paused", failure.data!!["reason"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun `a link closed by the freeze or a timeout of a frozen app says paused, of a running app it says what it was`() {
        for (pkg in FIXTURE_PACKAGES) {
            for (error in listOf<Exception>(ConnectionLostException("app disconnected"), RequestTimeoutException("no answer in 10 s"))) {
                fake.layoutHook = { throw error }
                fake.pausedApps = setOf(pkg)
                assertEquals(text(pkg), assertFailsWith<ClientException> { layout(pkg) }.message, "$pkg ${error.javaClass.simpleName}")
                fake.pausedApps = emptySet()
                assertEquals(error.message, assertFailsWith<ClientException> { layout(pkg) }.message, "$pkg running: as it was")
            }
        }
    }

    /** The app's stores (`data.*`) are live reads of the app too: they end with the paused sentence, for every fixture and every operation. */
    @Test
    fun `a data read that hangs while the app freezes fails with the paused text, every data operation, every fixture`() {
        val ops = listOf("data.list", "data.db.schema", "data.db.query", "data.prefs.read", "data.proto.read", "data.files.list", "data.files.read", "data.db.exec", "data.files.mkdir")
        for (pkg in FIXTURE_PACKAGES) for (op in ops) {
            fake.pausedApps = emptySet()
            fake.sidekick = FakeSidekick { _, _ -> error("unused") }.let { hung ->
                object : io.yamsergey.dta.daemon.connection.AppConnection by hung {
                    override suspend fun request(method: String, params: kotlinx.serialization.json.JsonObject?, timeout: kotlin.time.Duration?): kotlinx.serialization.json.JsonElement { delay(60_000); error("unreachable") }
                }
            }
            val spec = io.yamsergey.dta.protocol.ops.Catalog[op]
            val params = buildJsonObject {
                put("app", pkg)
                spec.params.filter { it.required }.forEach { p ->
                    when (p.type) {
                        io.yamsergey.dta.protocol.ops.ParamType.STRING -> put(p.name, if (p.name == "path") "data:/x" else if (p.name == "sql") "select 1" else "x")
                        io.yamsergey.dta.protocol.ops.ParamType.STRING_LIST -> put(p.name, kotlinx.serialization.json.buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("x")) })
                        else -> Unit
                    }
                }
            }
            val started = System.currentTimeMillis()
            kotlin.concurrent.thread { Thread.sleep(200); fake.pausedApps = setOf(pkg) }
            val failure = runBlocking { withTimeout(10_000) { runCatching { dispatcher.dispatch(op, params, io.yamsergey.dta.protocol.ops.ClientKind.IDE) }.exceptionOrNull() } } as ClientException
            assertTrue(System.currentTimeMillis() - started < 5_000, "$pkg $op: promptly")
            assertEquals(text(pkg), failure.message, "$pkg $op")
            assertEquals("paused", failure.data!!["reason"]!!.jsonPrimitive.content, "$pkg $op")
        }
    }
}
