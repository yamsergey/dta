package io.yamsergey.dta.daemon

import io.yamsergey.dta.client.DaemonClient
import io.yamsergey.dta.daemon.network.NetworkStorage
import io.yamsergey.dta.daemon.network.NetworkStorageSettings
import io.yamsergey.dta.daemon.network.StorageSwitchException
import io.yamsergey.dta.daemon.network.StorageSwitching
import io.yamsergey.dta.daemon.server.ClientException
import io.yamsergey.dta.daemon.server.DaemonServer
import io.yamsergey.dta.daemon.server.FakeOperations
import io.yamsergey.dta.daemon.server.OperationDispatcher
import io.yamsergey.dta.daemon.server.Selector
import io.yamsergey.dta.daemon.server.StateFile
import io.yamsergey.dta.protocol.network.StorageMoved
import io.yamsergey.dta.protocol.ops.AdbInfo
import io.yamsergey.dta.protocol.ops.Catalog
import io.yamsergey.dta.protocol.ops.ClientKind
import io.yamsergey.dta.protocol.ops.DaemonStatus
import io.yamsergey.dta.protocol.ops.VersionIdentity
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Feature 076 B1 (contracts/network-storage.md): the setting `network.storage`, `.set` (plugin only) and `.watch`. */
class NetworkStorageOpsTest {
    private val home = Files.createTempDirectory("dta-storage").toFile()
    private val logged = mutableListOf<String>()

    private class FakeSwitch : StorageSwitching {
        var on = 0
        var off = 0
        var fail: StorageSwitchException? = null
        override var active = "session"
        override suspend fun on(): StorageMoved { fail?.let { throw it }; on++; active = "disk"; return StorageMoved(entries = 7, bodies = 2, ms = 5) }
        override suspend fun off(): Int { fail?.let { throw it }; off++; active = "session"; return 3 }
    }

    private val switch = FakeSwitch()
    private fun storage(h: File = home) = NetworkStorage(h, NetworkStorageSettings(h) { logged += it }, switch)
    private val fake = FakeOperations()
    private val control = storage()
    private val dispatcher = OperationDispatcher(fake, Selector(fake::devices, fake::apps), storage = control)

    private fun call(method: String, kind: ClientKind?, params: JsonObject? = null) = runBlocking { dispatcher.dispatch(method, params, kind) }
    private fun set(kind: ClientKind?, on: Boolean) = call("network.storage.set", kind, buildJsonObject { put("keepOnDisk", on) })
    private val settingFile get() = File(home, "network-storage.json")

    @Test
    fun `every kind reads the setting, off by default, and the statement says what that means`() {
        for (kind in ClientKind.entries + null) {
            val r = call("network.storage", kind).result.jsonObject
            assertEquals(false, r["keepOnDisk"]!!.jsonPrimitive.boolean, "$kind")
            assertEquals("session", r["active"]!!.jsonPrimitive.content)
            assertEquals(false, r["onDisk"]!!.jsonObject["exists"]!!.jsonPrimitive.boolean)
            assertEquals("History is kept only while DTA runs.", r["statement"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun `the plugin turns it on and off, and the answer says what moved and what closed`() {
        val on = set(ClientKind.IDE, true).result.jsonObject
        assertEquals(true, on["keepOnDisk"]!!.jsonPrimitive.boolean)
        assertEquals("disk", on["active"]!!.jsonPrimitive.content)
        assertEquals(7, on["moved"]!!.jsonObject["entries"]!!.jsonPrimitive.int)
        assertEquals(2, on["moved"]!!.jsonObject["bodies"]!!.jsonPrimitive.int)
        assertTrue(settingFile.readText().replace(Regex("\\s"), "").contains("\"keepOnDisk\":true"))
        assertEquals(true, call("network.storage", ClientKind.CLI).result.jsonObject["keepOnDisk"]!!.jsonPrimitive.boolean)
        val off = set(ClientKind.IDE, false).result.jsonObject
        assertEquals(false, off["keepOnDisk"]!!.jsonPrimitive.boolean)
        assertEquals(3, off["closedEpochs"]!!.jsonPrimitive.int)
        assertEquals("session", off["active"]!!.jsonPrimitive.content)
        assertEquals(1 to 1, switch.on to switch.off)
    }

    @Test
    fun `the setting is kept across a restart`() {
        set(ClientKind.IDE, true)
        assertTrue(NetworkStorageSettings(home) { }.keepOnDisk)
    }

    @Test
    fun `cli, mcp and the plugin's agent server cannot change it, and are told where`() {
        for (kind in listOf(ClientKind.CLI, ClientKind.MCP, ClientKind.MCP_HTTP, null)) {
            val e = assertFailsWith<ClientException> { set(kind, true) }
            assertEquals("Only the DTA plugin can change where history is kept (Settings › Tools › DTA › Network history).", e.message, "$kind")
        }
        assertEquals(0, switch.on)
        assertFalse(settingFile.exists())
    }

    @Test
    fun `setting the value it already has does nothing`() {
        val r = set(ClientKind.IDE, false).result.jsonObject
        assertEquals(false, r["keepOnDisk"]!!.jsonPrimitive.boolean)
        assertNull(r["closedEpochs"])
        assertEquals(0, switch.off)
        set(ClientKind.IDE, true); set(ClientKind.IDE, true)
        assertEquals(1, switch.on)
    }

    @Test
    fun `a move that fails leaves the state and names the step`() {
        switch.fail = StorageSwitchException("copying bodies", "No space left on device (store/bodies)")
        val e = assertFailsWith<ClientException> { set(ClientKind.IDE, true) }
        assertEquals("Keep on disk stays off: copying bodies failed: No space left on device (store/bodies)", e.message)
        assertEquals(false, call("network.storage", ClientKind.IDE).result.jsonObject["keepOnDisk"]!!.jsonPrimitive.boolean)
        assertFalse(settingFile.exists())
        // And the other way.
        switch.fail = null
        set(ClientKind.IDE, true)
        switch.fail = StorageSwitchException("closing live epochs", "database is locked")
        val e2 = assertFailsWith<ClientException> { set(ClientKind.IDE, false) }
        assertEquals("Keep on disk stays on: closing live epochs failed: database is locked", e2.message)
        assertEquals(true, call("network.storage", ClientKind.IDE).result.jsonObject["keepOnDisk"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `the setting file is owner only and written whole`() {
        set(ClientKind.IDE, true)
        assertEquals(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), Files.getPosixFilePermissions(settingFile.toPath()))
        assertEquals(listOf("network-storage.json"), home.list()!!.filter { it.startsWith("network-storage") })
    }

    @Test
    fun `a file that cannot be read means off, and the log says so`() {
        settingFile.writeText("{ not json")
        assertFalse(NetworkStorageSettings(home) { logged += it }.keepOnDisk)
        assertTrue(logged.any { "network-storage.json" in it && "off" in it }, "$logged")
    }

    @Test
    fun `agents json is owner only`() {
        AgentSettings(home).setRedaction(false)
        assertEquals(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), Files.getPosixFilePermissions(File(home, "agents.json").toPath()))
    }

    @Test
    fun `the read is an agent tool, the set is not`() {
        assertTrue("network.storage" in Catalog.agentTools.map { it.name })
        assertTrue("network.storage.set" !in Catalog.agentTools.map { it.name })
    }

    // --- the watch

    private val identity = VersionIdentity("0.1.0", "2026-10-28T10:00:00Z", 1)
    private val state = StateFile(File(home, "daemon"))
    private val server: DaemonServer by lazy {
        DaemonServer(
            identity, state, dispatcher, fake, Selector(fake::devices, fake::apps),
            status = { clients -> DaemonStatus(identity, 1, 5, home.path, AdbInfo("/fake/adb", true), clients, fake.devices(), emptyList()) },
            onStop = { reason -> server.stop(reason) },
        ).also { it.start() }
    }

    @AfterTest
    fun tearDown() { runCatching { server.stop(null) } }

    private fun connect(kind: ClientKind) = runBlocking { DaemonClient.connect(server.port, state.token()!!, kind, identity) }

    @Test
    fun `the plugin's connection watches the setting and is told each change`() = runBlocking<Unit> {
        val settings = connect(ClientKind.IDE)
        val tab = connect(ClientKind.IDE)
        val seen = async { withTimeout(5_000) { tab.storageEvents().take(3).toList() } }
        delay(300)
        settings.call("network.storage.set", buildJsonObject { put("keepOnDisk", true) })
        settings.call("network.storage.set", buildJsonObject { put("keepOnDisk", false) })
        val events = seen.await()
        assertEquals(false, events[0]["selection"]!!.jsonObject["result"]!!.jsonObject["keepOnDisk"]!!.jsonPrimitive.boolean, "the first answer holds the setting")
        assertEquals(listOf(true, false), events.drop(1).map { it["storage"]!!.jsonObject["keepOnDisk"]!!.jsonPrimitive.boolean })
        settings.close(); tab.close()
    }

    @Test
    fun `only the plugin's connection watches it`() = runBlocking<Unit> {
        val cli = connect(ClientKind.CLI)
        assertTrue(runCatching { withTimeout(5_000) { cli.storageEvents().first() } }.isFailure)
        cli.close()
    }
}
