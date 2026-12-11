package io.yamsergey.dta.daemon.store

import io.yamsergey.dta.daemon.DtaDaemon
import io.yamsergey.dta.protocol.network.BodyInfo
import io.yamsergey.dta.protocol.network.BodyPart
import io.yamsergey.dta.protocol.network.Completeness
import io.yamsergey.dta.protocol.network.Header
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import io.yamsergey.dta.protocol.network.NetworkLibraries
import io.yamsergey.dta.protocol.network.NetworkEntry
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What a child writes: 10,000 entries with seeded values, a body, a partial body, browser steps; then more until killed. */
object SessionAtRestChild {
    val SEEDS = listOf("SEEDURL076", "SEEDHEADER076", "SEEDREQBODY076", "SEEDBODY076", "SEEDPARTIAL076", "SEEDBROWSER076", "SEEDDEVICE076")

    @JvmStatic
    fun main(args: Array<String>) {
        val (home, mode) = args
        val store: HistoryStore
        var daemon: DtaDaemon? = null
        if (mode == "session") {
            daemon = DtaDaemon.withoutAdb("no adb in this test", File(home))
            store = daemon.hostStoreForTest()
        } else {
            store = HostStore(File(home, "store"))
        }
        val e = store.openEpoch(DeviceIdentity("dev1", "emulator-SEEDDEVICE076", "Pixel"), "io.example", InstallationInfo("1.0", 1, 1, "aa"), "j1", 1)
        var i = 0
        fun batch(n: Int) {
            store.putEntries(e.id, (i until i + n).map { k ->
                val browser = k % 4 == 0
                HttpEntry(
                    "r1-1:$k", "r1-1", k.toLong(), if (browser) (if (k % 8 == 0) NetworkLibraries.WEBVIEW else NetworkLibraries.CUSTOM_TAB) else "okhttp3",
                    method = "GET", url = "https://api.example.test/${if (browser) "SEEDBROWSER076" else "SEEDURL076"}/$k", state = HttpState.COMPLETE, status = 200,
                    requestHeaders = listOf(Header("X-Token", "SEEDHEADER076-$k")),
                    requestBody = BodyInfo(BodyPart.REQUEST, 40, completeness = Completeness.COMPLETE, preview = "SEEDREQBODY076 $k"),
                )
            })
            i += n
        }
        batch(10_000)
        store.putBody(e.id, "r1-1:1", BodyPart.RESPONSE, ByteArrayInputStream(ByteArray(200_000) { "SEEDBODY076".toByteArray()[it % 11] }))
        store.partial(e.id, "r1-1:2", BodyPart.RESPONSE).append(ByteArray(150_000) { "SEEDPARTIAL076".toByteArray()[it % 14] })
        println("READY")
        System.out.flush()
        while (true) { batch(100); Thread.sleep(5) }
    }
}

/** Feature 076 A3 (SC-001, US3): no seeded value is readable in any file of the home, running, after kill -9, or in a copy. */
class SessionAtRestTest {
    @TempDir
    lateinit var base: File

    private fun scan(home: File): Map<String, Set<String>> {
        val found = SessionAtRestChild.SEEDS.associateWith { mutableSetOf<String>() }
        home.walkTopDown().filter { it.isFile }.forEach { f ->
            val text = String(f.readBytes(), Charsets.ISO_8859_1)
            SessionAtRestChild.SEEDS.forEach { if (text.contains(it)) found.getValue(it) += f.name }
        }
        return found
    }

    private fun runChild(home: File, mode: String, body: (Process) -> Unit) {
        val java = File(System.getProperty("java.home"), "bin/java").path
        val p = ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), SessionAtRestChild::class.java.name, home.path, mode).redirectErrorStream(true).start()
        try {
            val r = p.inputStream.bufferedReader()
            val until = System.currentTimeMillis() + 120_000
            var ready = false
            val lines = StringBuilder()
            while (System.currentTimeMillis() < until) {
                val line = r.readLine() ?: break
                if (line == "READY") { ready = true; break }
                lines.append(line).append('\n')
            }
            assertTrue(ready, "the child did not become ready: $lines")
            body(p)
        } finally {
            p.destroyForcibly().waitFor()
        }
    }

    @Test
    fun `a plain store shows every seed (the control)`() {
        val home = File(base, "plain").also { it.mkdirs() }
        runChild(home, "plain") { p ->
            Thread.sleep(300)
            p.destroyForcibly().waitFor()
        }
        val found = scan(home)
        // The plain store holds all of them except the device serial that is only in a column of the plain db.
        SessionAtRestChild.SEEDS.forEach { assertTrue(found.getValue(it).isNotEmpty(), "the control must find $it, found $found") }
    }

    @Test
    fun `the session store shows no seed while running, after kill -9, or in a copy`() {
        val home = File(base, "session").also { it.mkdirs() }
        runChild(home, "session") { p ->
            repeat(5) {
                Thread.sleep(300)
                assertEquals(SessionAtRestChild.SEEDS.associateWith { emptySet<String>() }, scan(home), "while running (#$it)")
            }
            p.destroyForcibly().waitFor()
        }
        assertTrue(home.walkTopDown().any { it.isFile && it.name == "dta.db" }, "the session database exists")
        assertEquals(SessionAtRestChild.SEEDS.associateWith { emptySet<String>() }, scan(home), "after kill -9")
        val copy = File(base, "copy")
        home.copyRecursively(copy)
        assertEquals(SessionAtRestChild.SEEDS.associateWith { emptySet<String>() }, scan(copy), "in a copy")
    }
}
