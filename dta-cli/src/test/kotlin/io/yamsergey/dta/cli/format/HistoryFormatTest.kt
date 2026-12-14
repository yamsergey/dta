package io.yamsergey.dta.cli.format

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 066 T030: the app's history in the terminal (the operations contract). */
class HistoryFormatTest {
    private val f = Formatters(Style.PLAIN)
    private val mb = 1024L * 1024

    @Test
    fun `the device and this computer, then each installation with what deletes it`() {
        val text = f.format("network.history", Json.parseToJsonElement(
            """{"device":{"entries":1204,"bytes":${212 * mb},"earliestMs":0,"latestMs":60000,"archivedEntries":1156,"keepBytes":${256 * mb},"warnBytes":${512 * mb}},
               "archive":{"entries":8930,"bytes":${1434 * mb},"earliestMs":0,"latestMs":60000,"installations":[
                 {"id":3,"versionName":"1.4.2","versionCode":42,"epochs":[
                   {"id":"e1","openedMs":0,"closedMs":30000,"reason":"cleared","entries":1930,"bytes":${410 * mb}},
                   {"id":"e2","openedMs":30000,"entries":5100,"bytes":${820 * mb}}]}]},
               "hostOnly":3896}""",
        ))
        val lines = text.lines()
        assertTrue(lines[0].startsWith("Device") && "1204 entries" in lines[0] && "212.0 MB" in lines[0] && "96% archived" in lines[0], lines[0])
        assertTrue("keeps 256.0 MB, warns above 512.0 MB" in lines[1], lines[1])
        assertTrue(lines[2].startsWith("This computer") && "8930 entries" in lines[2] && "1.4 GB" in lines[2] && "3896 kept here only" in lines[2], lines[2])
        assertEquals("  1.4.2 (42)  install 3", lines[3])
        assertTrue("cleared" in lines[4] && "delete: dta archive delete --epoch e1" in lines[4], lines[4])
        assertTrue("live" in lines[5] && "delete" !in lines[5], lines[5])
    }

    @Test
    fun `an archive made anew by its format says so with why, in the history and in the daemon's status (071)`() {
        val why = "the archive was in format 3, from before the runs' counters (2026-11-22); it was cleared"
        val history = f.format("network.history", Json.parseToJsonElement("""{"deviceUnknown":"not running","archive":{"entries":0,"bytes":0,"startedOver":"$why"}}"""))
        assertTrue("archive started over: $why" in history, history)
        val status = f.format("daemon.status", Json.parseToJsonElement(
            """{"identity":{"version":"0.10.0","build":"b"},"pid":1,"uptimeMs":1000,"home":"/h","adb":{"available":true,"path":"/adb"},"clients":[],"devices":[],"connections":[],"archiveStartedOver":"$why"}""",
        ))
        assertTrue("archive started over: $why" in status, status)
        val plain = f.format("daemon.status", Json.parseToJsonElement(
            """{"identity":{"version":"0.10.0","build":"b"},"pid":1,"uptimeMs":1000,"home":"/h","adb":{"available":true,"path":"/adb"},"clients":[],"devices":[],"connections":[]}""",
        ))
        assertTrue("started over" !in plain, plain)
    }

    @Test
    fun `an unknown device part says why, and a held trim its reason`() {
        val unknown = f.format("network.history", Json.parseToJsonElement(
            """{"deviceUnknown":"the app is not running","archive":{"entries":0,"bytes":0}}""",
        ))
        assertTrue(unknown.lines()[0].startsWith("Device") && "unknown: the app is not running" in unknown.lines()[0], unknown)
        val held = f.format("network.history", Json.parseToJsonElement(
            """{"device":{"entries":70712,"bytes":${1126 * mb},"keepBytes":${256 * mb},"warnBytes":${512 * mb},"trimHeld":"no-archive","overWarning":true},"archive":{"entries":0,"bytes":0}}""",
        ))
        assertTrue("over its warning size" in held && "nothing archived yet" in held, held)
    }

    @Test
    fun `settings in force, and a clear that could not keep everything`() {
        assertEquals(
            "The device keeps 128.0 MB and warns above 384.0 MB; it removes what this computer archived, oldest first, until the history fits.",
            f.format("network.history.set", Json.parseToJsonElement("""{"keepBytes":${128 * mb},"warnBytes":${384 * mb}}""")),
        )
        assertEquals("Cleared 12 entries.", f.format("network.clear", Json.parseToJsonElement("""{"clearedEntries":12,"clearedAtMs":1}""")))
        assertEquals(
            "Cleared 12 entries. 2 entries and 3 bodies were not on this computer yet and are gone: the copy did not finish in 20 s.",
            f.format("network.clear", Json.parseToJsonElement("""{"clearedEntries":12,"clearedAtMs":1,"notKept":{"entries":2,"bodies":3,"reason":"the copy did not finish in 20 s"}}""")),
        )
    }

    @Test
    fun `the daemon status lists each client with its agent name and server (073 FR-008)`() {
        val text = f.format("daemon.status", Json.parseToJsonElement(
            """{"identity":{"version":"0.10.0","build":"b"},"pid":1,"uptimeMs":1000,"home":"/h","adb":{"available":true,"path":"/adb"},"clients":[{"kind":"mcp-http","version":"0.10.0","connectedAtMs":1,"name":"claude-code","agentVersion":"2.1.330","server":"http://127.0.0.1:7341/mcp"},{"kind":"cli","version":"0.10.0","connectedAtMs":2,"name":"dta CLI"}],"devices":[],"connections":[]}""",
        ))
        assertTrue("mcp-http 0.10.0 — claude-code 2.1.330 · http://127.0.0.1:7341/mcp" in text, text)
        assertTrue("cli 0.10.0 — dta CLI" in text, text)
    }

    @Test
    fun `a device the archive is still catching up with says how many records are left (069 FR-010)`() {
        fun text(catching: String) = f.format("network.history", Json.parseToJsonElement(
            """{"device":{"entries":10,"bytes":1,"keepBytes":${mb},"warnBytes":${mb}$catching},"archive":{"entries":0,"bytes":0}}""",
        ))
        assertTrue("Catching up: 4,966 records left to read from the device" in text(""","catchingUp":4966"""), text(""","catchingUp":4966"""))
        assertTrue("Catching up" !in text(""))
    }

    /** D-274 (076 contract network-storage): an epoch closed by turning Keep on disk off is labelled so in the history. */
    @Test
    fun `an epoch closed by turning Keep on disk off says so`() {
        val text = f.format("network.history", Json.parseToJsonElement(
            """{"deviceUnknown":"x","archive":{"entries":4,"bytes":1,"installations":[{"id":3,"versionName":"1","versionCode":1,"epochs":[
               {"id":"e1","openedMs":0,"closedMs":30000,"reason":"storage-switched","entries":4,"bytes":1},
               {"id":"e2","openedMs":0,"closedMs":30000,"reason":"cleared","entries":1,"bytes":1}]}]}}""",
        ))
        assertTrue("Keep on disk turned off" in text && "storage switched" !in text, text)
        assertTrue("cleared" in text, text)
    }

    /** D-269: what a delete left of the live history is said in the singular and the plural. */
    @Test
    fun `a delete says how many open epochs it left, singular and plural`() {
        fun text(kept: Int, confirmed: Boolean = true) = f.format("archive.delete", Json.parseToJsonElement(
            """{"confirmed":$confirmed,"removed":{"epochs":2,"entries":5,"bodiesFreed":1,"bytesFreed":10,"keptLive":$kept}}""",
        ))
        assertTrue("1 epoch on disk still open (Keep on disk is on): the live history is not deleted" in text(1), text(1))
        assertTrue("2 epochs on disk still open (Keep on disk is on): the live history is not deleted" in text(2), text(2))
        assertTrue("still open" !in text(0), text(0))
        assertTrue(text(1, confirmed = false).startsWith("Would remove"), text(1, confirmed = false))
    }
}
