package io.yamsergey.dta.daemon.store

import io.yamsergey.dta.daemon.DtaDaemon
import io.yamsergey.dta.protocol.network.BodyPart
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.File
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Feature 076 A4 (FR-012): the store of version 4 is cleared, once, and the clearing says what it cleared. */
class StoreVersion5Test {
    @TempDir
    lateinit var home: File

    private val store get() = File(home, "store")

    /** A history on disk as DTA 071 left it: [entries] entries, one body of about 3 MB, format version 4. */
    private fun oldHistory(entries: Int) {
        HostStore(store).use { s ->
            val e = s.openEpoch(DeviceIdentity("dev1", "emulator-5554"), "io.example", InstallationInfo("1.0", 1, 1, "aa"), "j1", 1)
            s.putEntries(e.id, (1..entries).map { HttpEntry("r1-1:$it", "r1-1", it.toLong(), "okhttp3", method = "GET", url = "https://api.example.test/$it", state = HttpState.COMPLETE, status = 200) })
            s.putBody(e.id, "r1-1:1", BodyPart.RESPONSE, ByteArrayInputStream(ByteArray(3_000_000) { (it % 251).toByte() }))
        }
        DriverManager.getConnection("jdbc:sqlite:${File(store, "dta.db").path}").use { c -> c.createStatement().use { it.execute("PRAGMA user_version=4") } }
    }

    private fun userVersion(): Int = DriverManager.getConnection("jdbc:sqlite:${File(store, "dta.db").path}").use { c ->
        c.createStatement().use { st -> st.executeQuery("PRAGMA user_version").use { it.next(); it.getInt(1) } }
    }

    @Test
    fun `the store is in version 5, and version 4 is started over`() {
        assertEquals(5, HostStore.SCHEMA.version)
        assertTrue(HostStore.SCHEMA.migrations[5] is Migration.StartOver)
    }

    @Test
    fun `a store of version 4 is cleared with its bodies and the clearing is counted`() {
        oldHistory(2_000)
        HostStore(store).use { s ->
            val why = assertNotNull(s.startedOver)
            val m = Regex("""history on disk cleared for the new storage model \(076\): (\d+(?:\.\d+)?) MB, (\d+) entries""").matchEntire(why)
            assertNotNull(m, "the clearing line: $why")
            assertEquals(2_000, m.groupValues[2].toInt())
            assertTrue(m.groupValues[1].toDouble() >= 3.0, "the bodies are counted: $why")
            assertEquals(emptyList(), s.listing().devices)
            assertTrue(File(store, "bodies").walk().none { it.isFile })
        }
        assertEquals(5, userVersion())
        HostStore(store).use { assertNull(it.startedOver, "cleared once") }
    }

    @Test
    fun `the daemon clears it at its start and logs the line once`() {
        oldHistory(1_500)
        val lines = mutableListOf<String>()
        DtaDaemon.withoutAdb("no adb in this test", home, log = { lines += it }).closeStore()
        val cleared = lines.filter { "history on disk cleared for the new storage model (076)" in it }
        assertEquals(1, cleared.size, "$lines")
        assertTrue(cleared.single().endsWith("MB, 1500 entries"), cleared.single())
        assertEquals(5, userVersion())
        val again = mutableListOf<String>()
        DtaDaemon.withoutAdb("no adb in this test", home, log = { again += it }).closeStore()
        assertEquals(emptyList(), again.filter { "cleared" in it })
    }

    @Test
    fun `without a history on disk the daemon says nothing and makes no store folder`() {
        val lines = mutableListOf<String>()
        DtaDaemon.withoutAdb("no adb in this test", home, log = { lines += it }).closeStore()
        assertEquals(emptyList(), lines)
        assertTrue(!store.exists(), "history on disk is written only when it is kept")
    }
}
