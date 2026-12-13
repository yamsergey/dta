package io.yamsergey.dta.daemon.store

import io.yamsergey.dta.protocol.network.BodyPart
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.File
import kotlin.test.Test

/** D-246 (011 FR-012, regression of D-051/D-028): every folder and file the history makes under the DTA home is owner-only, whatever the umask. */
class HistoryFoldersOwnerOnlyTest {
    @TempDir lateinit var tmp: File

    @Test
    fun `bodies, their folders and partial bodies are owner-only`() {
        val home = File(tmp, "home").also { it.mkdirs() }
        val store = HostStore(File(home, "session"))
        val e = store.openEpoch(DeviceIdentity("dev1", "d", "Pixel"), "io.example", InstallationInfo("1.0", 1, 1, "aa"), "j1", 1)
        store.putBody(e.id, "r1-1:1", BodyPart.RESPONSE, ByteArrayInputStream(ByteArray(5_000) { it.toByte() }))
        store.partial(e.id, "r1-1:2", BodyPart.RESPONSE).append(ByteArray(2_000))
        assertOwnerOnly(home)
    }

    @Test
    fun `encrypted bodies are owner-only too`() {
        val home = File(tmp, "home2").also { it.mkdirs() }
        val store = HostStore(DiskMedium(File(home, "session")), DirRemover(), FileBodyStore(File(home, "session/bodies")))
        val e = store.openEpoch(DeviceIdentity("dev1", "d", "Pixel"), "io.example", InstallationInfo("1.0", 1, 1, "aa"), "j1", 1)
        store.putBody(e.id, "r1-1:1", BodyPart.RESPONSE, ByteArrayInputStream(ByteArray(100) { it.toByte() }))
        assertOwnerOnly(home)
    }
}
