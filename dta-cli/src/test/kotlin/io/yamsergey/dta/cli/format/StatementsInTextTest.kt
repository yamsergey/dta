package io.yamsergey.dta.cli.format

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 077 FR-010 (D-305, D-306): the command line's text carries the statements the structured answer carries: nothing matched and what was
 * searched, what an answer left out and how to read it, the app still reading its earlier history. The text prints the answer's own
 * words; it does not make up a second wording.
 */
class StatementsInTextTest {
    private val f = Formatters(Style.PLAIN)
    private fun text(op: String, json: String) = f.format(op, Json.parseToJsonElement(json))

    private val note = "nothing matched url (given, not shown) in the app's current run (0 entries searched); the same call without those filters lists every entry"

    @Test
    fun `an empty network list says nothing matched and what was searched`() {
        val t = text("network.list", """{"entries":[],"note":"$note","coverage":{"searched":0}}""")
        assertTrue(note in t, t)
    }

    @Test
    fun `an empty network search says nothing matched and what was searched`() {
        val t = text("network.search", """{"entries":[],"note":"$note"}""")
        assertTrue(note in t, t)
    }

    @Test
    fun `an empty timeline read says nothing matched and what was searched`() {
        val said = "nothing matched kinds app/qa.none among the 4 events read from the start of the kept timeline; timeline.events without those filters lists every event"
        val t = text("timeline.events", """{"events":[],"next":"s:4","note":"$said"}""")
        assertTrue(said in t, t)
        assertTrue(t.trimEnd().lines().last().startsWith("next:"), "the cursor stays the last line:\n$t")
    }

    @Test
    fun `an empty timeline sequence says nothing matched and what was searched`() {
        val said = "nothing matched kinds app/qa.none among the 1 rows read; timeline.sequence without those filters lists every step"
        val t = text("timeline.sequence", """{"steps":[],"total":1,"lanes":[],"note":"$said"}""")
        assertTrue(said in t, t)
    }

    @Test
    fun `a list that is empty only because this computer is behind says so first, not that there are no entries`() {
        val t = text("network.list", """{"entries":[],"coverage":{"searched":0,"hostLagRecords":10301}}""")
        assertTrue("No entries." !in t, t)
        assertEquals("Nothing to show yet: 10301 records not read from the device yet. Ask again shortly.", t.lines().first(), t)
        assertEquals(1, Regex("records not read").findAll(t).count(), t)
    }

    @Test
    fun `an export that could not read the whole history says how much it lacks`() {
        val t = text("network.export", """{"file":"/tmp/a.har","entries":100,"webSocketMessages":0,"bodies":0,"bodiesOmitted":0,"recordsNotRead":2900}""")
        assertTrue("2900 records on the device were not read and are not in the file" in t, t)
    }

    @Test
    fun `an answer without a filter keeps its text, and a statement the text already has is not printed twice`() {
        val plain = text("network.list", """{"entries":[],"coverage":{"searched":0}}""")
        assertTrue("No entries." in plain && "nothing matched" !in plain, plain)
        val once = text("network.list", """{"entries":[],"note":"$note","coverage":{"searched":0}}""")
        assertEquals(1, Regex(Regex.escape(note)).findAll(once).count(), once)
    }

    @Test
    fun `a statement of any answer that its text drops is added, how and note`() {
        val t = text("data.list", """{"stores":[],"omitted":[{"kind":"items","count":5}],"how":"data.list left out 5 of 9 stores: give output=<file> for the whole answer"}""")
        assertTrue("give output=<file> for the whole answer" in t, t)
    }

    @Test
    fun `the history says the app is still reading its earlier history, as the list does`() {
        val reading = text("network.history", """{"device":{"entries":316,"bytes":1000,"keepBytes":1000,"warnBytes":2000,"reading":true},"archive":{"entries":200000,"bytes":1000}}""")
        assertTrue("still reading its earlier history" in reading, reading)
        val done = text("network.history", """{"device":{"entries":316,"bytes":1000,"keepBytes":1000,"warnBytes":2000,"reading":false},"archive":{"entries":0,"bytes":0}}""")
        assertFalse("still reading" in done, done)
    }

    /** D-305 (CLIENT-086 on the device: `dta network search qa-no-such-term` printed "Not found." and the scope line, not the note). */
    @Test
    fun `a streamed search that found nothing says what was searched, as its structured answer does`() {
        val note = "nothing matched q: 1 word, not shown in the app's current run; `dta network list` without the query lists every entry"
        val end = f.findEnd(Json.parseToJsonElement("""{"entries":[],"state":"done","note":"$note"}""") as kotlinx.serialization.json.JsonObject, 0)
        assertTrue(note in end, end)
        assertEquals(1, Regex(Regex.escape(note)).findAll(end).count(), end)
        val none = f.findEnd(Json.parseToJsonElement("""{"entries":[],"state":"done"}""") as kotlinx.serialization.json.JsonObject, 0)
        assertFalse("nothing matched" in none, none)
    }

    @Test
    fun `an empty list of a stopped app's archive does not say there are no entries`() {
        for (op in listOf("network.list", "network.search")) {
            val t = text(op, """{"entries":[],"coverage":{"searched":0},"scope":{"archive":false,"entries":0,"explicit":"all","deviceNotRead":true}}""")
            assertTrue("No entries." !in t && "Not found." !in t, t)
            assertTrue("was not read" in t && "Start the app" in t, t)
        }
    }

    @Test
    fun `a streamed search of a stopped app says the device was not read, as the list does`() {
        val t = f.findEnd(Json.parseToJsonElement("""{"entries":[],"state":"done","scope":{"archive":false,"entries":0,"explicit":"all","deviceNotRead":true}}""") as kotlinx.serialization.json.JsonObject, 0)
        assertTrue("Not found." !in t, t)
        assertTrue("was not read" in t && "Start the app" in t, t)
    }

    @Test
    fun `an answer from the copy of a stopped app is shown with the daemon's account of it`() {
        val t = text("network.list", """{"entries":[],"coverage":{"searched":0},"scope":{"archive":false,"entries":0,"deviceNotRead":true,"notRead":"the app is not running: this answer is this computer's copy (newest entry 2026-12-28 10:00:00). The rest was not read. Start the app and ask again"}}""")
        assertTrue("this computer's copy (newest entry 2026-12-28 10:00:00)" in t, t)
    }

    private val copy = "the app is not running: this answer is this computer's copy. The rest was not read. Start the app and ask again"

    @Test
    fun `links, an export and a socket read from the copy of a stopped app say so`() {
        val scope = """{"archive":false,"entries":0,"deviceNotRead":true,"notRead":"$copy"}"""
        val links = text("links.list", """{"entries":[],"coverage":{"searched":0},"scope":$scope}""")
        assertTrue(copy in links, links)
        assertTrue("No links have reached the app." !in links, links)
        val exported = text("network.export", """{"file":"/tmp/a.har","entries":1,"webSocketMessages":0,"bodies":0,"scope":$scope}""")
        assertTrue(copy in exported, exported)
        val socket = text("network.entry", """{"entry":{"type":"ws","id":"r:1","runId":"r","timeMs":1,"library":"okhttp3-ws","url":"wss://h/l","state":"open"},"notRead":"$copy"}""")
        assertTrue(copy in socket, socket)
    }

    @Test
    fun `the timeline and the sequence of a stopped app say so`() {
        val events = text("timeline.events", """{"events":[],"next":"s:0","notRead":"$copy"}""")
        assertTrue(copy in events && "No events on this computer." in events, events)
        val sequence = text("timeline.sequence", """{"steps":[],"total":0,"lanes":[],"notRead":"$copy"}""")
        assertTrue(copy in sequence && "Nothing recorded yet." !in sequence, sequence)
    }
}
