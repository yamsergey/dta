package io.yamsergey.dta.daemon.network

import io.yamsergey.dta.daemon.connection.RpcResult
import io.yamsergey.dta.daemon.store.DeviceIdentity
import io.yamsergey.dta.daemon.store.DirRemover
import io.yamsergey.dta.daemon.store.SessionKey
import io.yamsergey.dta.protocol.network.BodyInfo
import io.yamsergey.dta.protocol.network.BodyPart
import io.yamsergey.dta.protocol.network.Completeness
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import io.yamsergey.dta.protocol.network.NetworkQuery
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration

/**
 * D-315 (076 FR-005, FR-006): "Keep on disk" turned while a body is being copied. The copy goes on in the store history goes to now: the body is
 * whole and byte-exact there, nothing is written to the store left behind, and the history goes on being recorded.
 */
class CopyAcrossSwitchTest {
    @TempDir
    lateinit var home: File

    /** Runs [during] while the answer to the [at]-th piece is on its way. */
    private class SwitchingApp(private val at: Int, private val during: suspend () -> Unit) : FakeJournalApp() {
        var pieces = 0
        /** Asked at every piece after [during] ran. */
        var after: () -> Unit = {}
        override suspend fun requestFull(method: String, params: JsonObject?, timeout: Duration?): RpcResult {
            if (method == "network_body_range" && pieces >= at) after()
            val answer = super.requestFull(method, params, timeout)
            if (method == "network_body_range" && ++pieces == at) during()
            return answer
        }
    }

    private val size = 1_000_000
    private val bytes = ByteArray(size) { ((it * 31L + it / 977) % 251).toByte() }

    private fun entry(app: FakeJournalApp, n: Int, body: ByteArray) {
        val e = HttpEntry("r1-1:$n", "r1-1", n.toLong(), "okhttp3", method = "GET", url = "https://api.example.test/$n", state = HttpState.COMPLETE, status = 200,
            responseBody = BodyInfo(BodyPart.RESPONSE, body.size.toLong(), completeness = Completeness.COMPLETE, binary = true))
        app.record(e)
        app.bodies[e.id to BodyPart.RESPONSE] = body
    }

    private fun files(folder: String) = File(home, folder).walkTopDown().filter { it.isFile }.map { it.relativeTo(home).path }.toList()

    private suspend fun check(sw: StorageSwitch, app: FakeJournalApp, index: HostIndex) {
        suspend fun held(id: String): ByteArray {
            val live = assertNotNull(sw.store.liveEpoch("dev1", "io.example"))
            val ref = assertNotNull(sw.store.bodyRef(live.id, id, BodyPart.RESPONSE), "$id has its body on this computer")
            return assertNotNull(sw.store.openBody(assertNotNull(ref.sha256))).use { it.readBytes() }
        }
        assertNull(sw.store.archivingStopped, "the history goes on being recorded")
        assertContentEquals(bytes, held("r1-1:1"), "the body as the app sent it")
        assertEquals(emptyList(), index.pendingBodies(), "nothing is left to copy")
        // what comes after is recorded too
        val later = ByteArray(300_000) { (it % 13).toByte() }
        entry(app, 2, later)
        index.list(NetworkQuery())
        index.pendingBodies().forEach { index.copyBody(it.entryId, it.part) }
        assertContentEquals(later, held("r1-1:2"), "a body received after the switch")
    }

    @ParameterizedTest
    @ValueSource(ints = [1, 2, 4])
    fun `turned on during a copy the body is whole on disk and no session folder comes back`(piece: Int) = runBlocking<Unit> {
        val sw = StorageSwitch.start(home, SessionKey.generate(), keepOnDisk = false, remover = DirRemover { it.deleteRecursively() })
        try {
            val app = SwitchingApp(piece) { sw.on() }
            val index = HostIndex(sw.store, DeviceIdentity("dev1", "emulator-5554"), "io.example") { app }
            entry(app, 1, bytes)
            index.list(NetworkQuery())
            index.copyBody("r1-1:1", BodyPart.RESPONSE)
            assertEquals("disk", sw.active, "precondition: turned on during the copy")
            assertFalse(File(home, "session").exists(), "the session folder stays deleted: ${files("session")}")
            check(sw, app, index)
            assertFalse(File(home, "session").exists(), "the session folder stays deleted: ${files("session")}")
            assertEquals(emptyList(), files("store/partial"), "no partial file is left")
        } finally {
            sw.store.close()
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [1, 2, 4])
    fun `turned off during a copy the body is whole in the session and no more of it is written to disk`(piece: Int) = runBlocking<Unit> {
        val sw = StorageSwitch.start(home, SessionKey.generate(), keepOnDisk = true, remover = DirRemover { it.deleteRecursively() })
        try {
            fun onDisk() = File(home, "store/partial").walkTopDown().filter { it.isFile }.sumOf { it.length() }
            var atSwitch = 0L
            val grown = mutableListOf<Long>()
            val app = SwitchingApp(piece) { sw.off(); atSwitch = onDisk() }
            app.after = { grown += onDisk() - atSwitch }
            val index = HostIndex(sw.store, DeviceIdentity("dev1", "emulator-5554"), "io.example") { app }
            entry(app, 1, bytes)
            index.list(NetworkQuery())
            index.copyBody("r1-1:1", BodyPart.RESPONSE)
            assertEquals("session", sw.active, "precondition: turned off during the copy")
            assertEquals(emptyList(), grown.filter { it > 0 }, "bytes of the body written under store/ after Keep on disk was turned off (FR-006)")
            check(sw, app, index)
            assertEquals(emptyList(), files("store/partial") + files("store/bodies") + files("session/partial"), "nothing of the body is on disk, no partial file is left")
        } finally {
            sw.store.close()
        }
    }

    /** A copy cut short earlier (the daemon was stopped) has its pieces on disk. Turned off, its epoch is closed: nobody finishes that copy, so the pieces go. */
    @Test
    fun `turned off with a copy cut short before, its pieces do not stay on disk and the body is copied into the session`() = runBlocking<Unit> {
        val sw = StorageSwitch.start(home, SessionKey.generate(), keepOnDisk = true, remover = DirRemover { it.deleteRecursively() })
        try {
            val app = SwitchingApp(3) { throw io.yamsergey.dta.daemon.connection.ConnectionLostException("app disconnected") }
            val index = HostIndex(sw.store, DeviceIdentity("dev1", "emulator-5554"), "io.example") { app }
            entry(app, 1, bytes)
            index.list(NetworkQuery())
            runCatching { index.copyBody("r1-1:1", BodyPart.RESPONSE) }
            assertEquals(1, files("store/partial").size, "precondition: pieces of the body are on disk")
            sw.off()
            assertEquals(emptyList(), files("store/partial"), "pieces nobody will finish")
            index.list(NetworkQuery())
            index.pendingBodies().forEach { index.copyBody(it.entryId, it.part) }
            check(sw, app, index)
        } finally {
            sw.store.close()
        }
    }
}
