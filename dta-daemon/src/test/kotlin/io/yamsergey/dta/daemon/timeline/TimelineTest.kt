package io.yamsergey.dta.daemon.timeline

import io.yamsergey.dta.protocol.layout.DegradationCodes
import io.yamsergey.dta.protocol.rpc.DegradationMarker
import io.yamsergey.dta.protocol.timeline.Kinds
import io.yamsergey.dta.protocol.timeline.Sources
import io.yamsergey.dta.protocol.timeline.TimelineEvent
import io.yamsergey.dta.protocol.timeline.TimelineRead
import io.yamsergey.dta.protocol.ui.WindowKind
import io.yamsergey.dta.protocol.ui.WindowRef
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Features 015/016 (T011): the host's timeline of one app, read with cursors and filters. */
class TimelineTest {
    private var now = 1_000L
    private val timeline = Timeline(session = "s1", bound = 5, clock = { now })

    private fun ev(epoch: Long, seq: Long, source: String = Sources.UI, kind: String = Kinds.ui("toast")) =
        TimelineEvent("$epoch:$seq", seq, monoMs = seq, wallMs = 10_000 + seq, source = source, kind = kind, title = "t$seq")

    private fun read(epoch: Long, vararg seqs: Long, dropped: Int = 0) =
        TimelineRead(epoch, seqs.map { ev(epoch, it) }, dropped, lastSeq = seqs.maxOrNull() ?: 0)

    private fun titles(page: List<TimelineEvent>) = page.map { it.title }

    @Test
    fun `catch-up then live pushes, read in order with a continuing cursor`() {
        timeline.ingest(read(7, 1, 2))
        assertTrue(timeline.pushed(ev(7, 3)))
        val first = timeline.page(since = null, limit = 2)
        assertEquals(listOf("t1", "t2"), titles(first.events))
        assertTrue(first.more)
        val second = timeline.page(since = first.next, limit = 10)
        assertEquals(listOf("t3"), titles(second.events))
        assertFalse(second.more)
        assertEquals(emptyList(), timeline.page(since = second.next, limit = 10).events)
    }

    @Test
    fun `a push out of order asks for a catch-up and is not stored`() {
        timeline.ingest(read(7, 1))
        assertFalse(timeline.pushed(ev(7, 3)))
        timeline.ingest(read(7, 2, 3))
        assertEquals(listOf("t1", "t2", "t3"), titles(timeline.page(null, 10).events))
    }

    @Test
    fun `events already stored are not duplicated`() {
        timeline.ingest(read(7, 1, 2))
        timeline.ingest(read(7, 2, 3))
        assertFalse(timeline.pushed(ev(7, 2)))
        assertEquals(listOf("t1", "t2", "t3"), titles(timeline.page(null, 10).events))
    }

    @Test
    fun `events the app's ring lost become a gap`() {
        timeline.ingest(read(7, 1))
        timeline.ingest(read(7, 5, dropped = 3))
        val events = timeline.page(null, 10).events
        assertEquals(listOf(Kinds.ui("toast"), Kinds.GAP, Kinds.ui("toast")), events.map { it.kind })
        assertEquals(3, events[1].gapCount)
        assertTrue(events[1].completeness.single().reason.startsWith("ui-events-dropped"))
    }

    @Test
    fun `a new process appends the end of the old one at the moment its link was lost`() {
        timeline.ingest(read(7, 1))
        now = 2_000
        timeline.connectionLost()
        now = 9_000
        timeline.ingest(read(8, 1))
        val events = timeline.page(null, 10).events
        assertEquals(listOf(Kinds.ui("toast"), Kinds.PROCESS_ENDED, Kinds.ui("toast")), events.map { it.kind })
        assertEquals(2_000, events[1].wallMs)
        assertEquals(Sources.TIMELINE, events[1].source)
    }

    @Test
    fun `a process that ended is recorded once`() {
        timeline.ingest(read(7, 1))
        timeline.connectionLost()
        timeline.processEnded()
        timeline.processEnded()
        timeline.ingest(read(8, 1))
        assertEquals(1, timeline.page(null, 10).events.count { it.kind == Kinds.PROCESS_ENDED })
    }

    @Test
    fun `beyond the bound the oldest go, and a reader behind them is told`() {
        val behind = timeline.page(null, 1).next
        timeline.ingest(read(7, 1, 2, 3, 4, 5, 6, 7))
        val page = timeline.page(behind, 10)
        assertEquals(Kinds.GAP, page.events.first().kind)
        assertTrue(page.events.first().completeness.single().reason.startsWith("ui-history-evicted"))
        assertEquals(listOf("t3", "t4", "t5", "t6", "t7"), titles(page.events.drop(1)))
    }

    @Test
    fun `a cursor of another timeline reads from the oldest, saying so`() {
        timeline.ingest(read(7, 1))
        val page = timeline.page("other:3", 10)
        assertEquals(Kinds.GAP, page.events.first().kind)
        assertEquals("t1", page.events[1].title)
    }

    @Test
    fun `filters by source, kind and time, and gaps and process ends always come`() {
        timeline.ingest(TimelineRead(7, listOf(ev(7, 1), ev(7, 2, Sources.INPUT, Kinds.CLICK), ev(7, 3, Sources.NETWORK, Kinds.NETWORK_REQUEST)), lastSeq = 3))
        timeline.ingest(TimelineRead(7, listOf(ev(7, 6)), dropped = 2, lastSeq = 6))
        assertEquals(listOf("t2", "t3", "t6"), titles(timeline.page(null, 10, sinceMs = 10_002).events.filter { it.kind != Kinds.GAP }))
        val inputs = timeline.page(null, 10, sources = setOf(Sources.INPUT)).events
        assertEquals(listOf(Kinds.CLICK, Kinds.GAP), inputs.map { it.kind })
        assertEquals(listOf("t3"), titles(timeline.page(null, 10, kinds = setOf(Kinds.NETWORK_REQUEST)).events.filter { it.kind != Kinds.GAP }))
    }

    @Test
    fun `the end cursor skips everything kept`() {
        timeline.ingest(read(7, 1, 2))
        assertEquals(emptyList(), timeline.page(timeline.end(), 10).events)
    }

    @Test
    fun `a window that is not the app's comes in as a ui event`() {
        timeline.ingest(read(7, 1))
        val id = timeline.hostWindow(appeared = true, WindowRef("permission", WindowKind.SYSTEM, app = false), at = 10_500, durationMs = null, appearedId = null)
        val e = timeline.page(null, 10).events.last()
        assertEquals(id, e.id)
        assertEquals(Kinds.ui("window-appeared"), e.kind)
        assertEquals(Sources.UI, e.source)
        assertFalse(e.ui!!.window!!.app)
    }

    @Test
    fun `facet changes in events reach the facet table`() {
        val change = io.yamsergey.dta.protocol.timeline.FacetChange("app.cart", "items")
        timeline.ingest(TimelineRead(7, listOf(ev(7, 1).copy(facets = listOf(change))), lastSeq = 1))
        assertEquals("items", timeline.facets.current(emptyList()).facets.single().value)
    }

    @Test
    fun `the kept events of the followed process are available for causes and states`() {
        timeline.ingest(read(7, 1, 2))
        timeline.connectionLost()
        timeline.ingest(read(8, 1))
        assertEquals(listOf("8:1"), timeline.currentEpochEvents().map { it.id })
        assertEquals(listOf("7:1", "7:2"), timeline.kept().filter { it.id.startsWith("7:") }.map { it.id })
    }

    // --- 077 US4 (T016, T017): gap classes, spans, compact form, file

    private fun pause(epoch: Long, seq: Long, from: Long, to: Long = from + 5_000, source: String = Sources.UI) = TimelineEvent(
        "$epoch:$seq", seq, monoMs = seq, wallMs = from, source = Sources.TIMELINE, kind = Kinds.GAP,
        gapFromMs = from, gapToMs = to, gapSource = source,
        completeness = listOf(DegradationMarker("ui", "${DegradationCodes.UI_BACKED_OFF}: too many changes; elements are not compared for 5 s")),
    )

    private fun click(epoch: Long, seq: Long) = ev(epoch, seq, Sources.INPUT, Kinds.CLICK)

    private fun ingest(vararg events: TimelineEvent) = timeline.ingest(TimelineRead(7, events.toList(), lastSeq = events.maxOf { it.seq }))

    private val big = Timeline(session = "s1", bound = 100, clock = { now })

    private fun ingestBig(vararg events: TimelineEvent) = big.ingest(TimelineRead(7, events.toList(), lastSeq = events.maxOf { it.seq }))

    @Test
    fun `a kinds list without the gap kind drops pause gaps only and says how many, per cause and source`() {
        ingestBig(click(7, 1), pause(7, 2, 10_000), pause(7, 3, 15_000), pause(7, 4, 20_000, source = Sources.APP), click(7, 5))
        val page = big.page(null, 50, kinds = setOf(Kinds.CLICK))
        assertEquals(listOf(Kinds.CLICK, Kinds.CLICK), page.events.map { it.kind })
        assertEquals(
            setOf(Triple(DegradationCodes.UI_BACKED_OFF, Sources.UI, 2), Triple(DegradationCodes.UI_BACKED_OFF, Sources.APP, 1)),
            page.gapsOmitted.map { Triple(it.cause!!, it.gapSource!!, it.count!!) }.toSet(),
        )
        assertTrue(page.gapsOmitted.all { it.kind == "gaps" })
        assertTrue(page.how!!.contains("timeline/gap"), page.how)
    }

    @Test
    fun `loss gaps and process ends stay when the gap kind is left out`() {
        ingestBig(click(7, 1), pause(7, 2, 10_000), click(7, 5))
        ingestBig(click(7, 9))
        big.ingest(TimelineRead(7, listOf(click(7, 12)), dropped = 3, lastSeq = 12))
        big.processEnded()
        val page = big.page(null, 50, kinds = setOf(Kinds.CLICK))
        assertEquals(listOf(Kinds.CLICK, Kinds.CLICK, Kinds.CLICK, Kinds.GAP, Kinds.CLICK, Kinds.PROCESS_ENDED), page.events.map { it.kind })
        assertEquals(3, page.events.first { it.kind == Kinds.GAP }.gapCount)
        assertEquals(1, page.gapsOmitted.single().count)
    }

    @Test
    fun `without a kinds list, or with the gap kind in it, every gap comes and nothing is omitted`() {
        ingestBig(click(7, 1), pause(7, 2, 10_000))
        assertEquals(listOf(Kinds.CLICK, Kinds.GAP), big.page(null, 50).events.map { it.kind })
        assertEquals(listOf(Kinds.CLICK, Kinds.GAP), big.page(null, 50, kinds = setOf(Kinds.CLICK, Kinds.GAP)).events.map { it.kind })
        assertEquals(emptyList(), big.page(null, 50).gapsOmitted)
        assertNull(big.page(null, 50).how)
        assertEquals(emptyList(), big.page(null, 50, kinds = setOf(Kinds.GAP)).gapsOmitted)
    }

    @Test
    fun `the count covers the page's own range, the rest is counted on the page that reaches it`() {
        ingestBig(pause(7, 1, 10_000), click(7, 2), click(7, 3), pause(7, 4, 15_000), click(7, 5))
        val first = big.page(null, 2, kinds = setOf(Kinds.CLICK))
        assertEquals(listOf("7:2", "7:3"), first.events.map { it.id })
        assertTrue(first.more)
        assertEquals(1, first.gapsOmitted.single().count)
        val second = big.page(first.next, 2, kinds = setOf(Kinds.CLICK))
        assertEquals(listOf("7:5"), second.events.map { it.id })
        assertEquals(1, second.gapsOmitted.single().count)
    }

    @Test
    fun `consecutive pause gaps of one cause and source merge into one span with the first one's id`() {
        ingestBig(click(7, 1), pause(7, 2, 10_000), pause(7, 3, 15_000), pause(7, 4, 20_000), click(7, 5))
        val page = big.page(null, 50, spans = true)
        assertEquals(listOf("7:1", "7:2", "7:5"), page.events.map { it.id })
        val span = page.events[1].gap!!
        assertEquals(DegradationCodes.UI_BACKED_OFF, span.cause)
        assertEquals(10_000, span.from)
        assertEquals(25_000, span.to)
        assertEquals(3, span.count)
        assertEquals(Sources.UI, page.events[1].gapSource)
    }

    /** D-216 (FR-005): a filter that matches no event of the app says so and names what was searched. */
    @Test
    fun `kinds that match nothing say so and name what was searched`() {
        ingestBig(click(7, 1), click(7, 2))
        val none = big.page(null, 50, kinds = setOf("app/qa.none"))
        assertTrue(none.events.isEmpty())
        assertTrue(none.note!!.contains("nothing matched") && none.note!!.contains("app/qa.none") && none.note!!.contains("2 events"), none.note)
        assertNull(big.page(null, 50, kinds = setOf(Kinds.CLICK)).note)
        assertNull(big.page(null, 50).note)
    }

    /** D-218 (FR-007): a touch inside a span must not be skipped when the page ends at the span. */
    @Test
    fun `paging with a limit across a pause span skips nothing and repeats nothing`() {
        ingestBig(
            pause(7, 1, 10_000), click(7, 2), pause(7, 3, 15_000), click(7, 4), pause(7, 5, 20_000), click(7, 6),
            pause(7, 7, 30_000, source = Sources.APP), click(7, 8),
        )
        val all = big.page(null, 50, spans = true).events.map { it.id }
        for (limit in 1..4) {
            val seen = mutableListOf<String>()
            var at: String? = null
            var guard = 0
            do {
                val page = big.page(at, limit, spans = true)
                seen += page.events.map { it.id }
                at = page.next
                assertTrue(guard++ < 20, "the cursor does not advance")
            } while (page.more)
            assertEquals(all, seen, "limit $limit: every event once, in order")
        }
    }

    @Test
    fun `a single pause gap is a span of one when spans are asked, and unchanged when they are not`() {
        ingestBig(pause(7, 2, 10_000))
        assertEquals(1, big.page(null, 50, spans = true).events.single().gap!!.count)
        assertNull(big.page(null, 50).events.single().gap)
    }

    @Test
    fun `an event of the gap's source between two pause gaps ends the span`() {
        ingestBig(pause(7, 1, 10_000), ev(7, 2, Sources.UI, Kinds.ui("toast")), pause(7, 3, 15_000), pause(7, 4, 20_000))
        val page = big.page(null, 50, spans = true)
        assertEquals(listOf("7:1", "7:2", "7:3"), page.events.map { it.id })
        assertEquals(listOf(1, 2), listOf(page.events[0], page.events[2]).map { it.gap!!.count })
    }

    @Test
    fun `an event of another source does not end the span, another source's gap is its own span`() {
        ingestBig(
            pause(7, 1, 10_000), click(7, 2), pause(7, 3, 15_000),
            pause(7, 4, 16_000, source = Sources.APP), pause(7, 5, 17_000),
        )
        val page = big.page(null, 50, spans = true)
        assertEquals(listOf("7:1", "7:2", "7:4"), page.events.map { it.id })
        assertEquals(listOf(3, null, 1), page.events.map { it.gap?.count })
    }

    @Test
    fun `a loss gap of the same source between two pause gaps ends the span`() {
        ingestBig(pause(7, 1, 10_000))
        big.ingest(TimelineRead(7, listOf(pause(7, 5, 20_000)), dropped = 3, lastSeq = 5))
        val page = big.page(null, 50, spans = true)
        assertEquals(listOf(Kinds.GAP, Kinds.GAP, Kinds.GAP), page.events.map { it.kind })
        assertEquals(listOf(1, null, 1), page.events.map { it.gap?.count })
    }

    @Test
    fun `a span's cursor is its last member, so the next page does not repeat the rest`() {
        ingestBig(pause(7, 1, 10_000), pause(7, 2, 15_000), click(7, 3))
        val first = big.page(null, 1, spans = true)
        assertEquals(listOf("7:1"), first.events.map { it.id })
        assertEquals(2, first.events.single().gap!!.count)
        assertEquals(listOf("7:3"), big.page(first.next, 10, spans = true).events.map { it.id })
    }

    @Test
    fun `spans are made over the unfiltered stream, excluded or not`() {
        ingestBig(pause(7, 1, 10_000), click(7, 2), pause(7, 3, 15_000))
        val page = big.page(null, 50, kinds = setOf(Kinds.GAP), spans = true)
        assertEquals(listOf("7:1"), page.events.map { it.id })
        assertEquals(2, page.events.single().gap!!.count)
    }

    @Test
    fun `the compact form is one line per event, time source kind summary and id`() {
        val zone = java.time.ZoneId.of("UTC")
        val lines = TimelineCompact.lines(
            listOf(
                TimelineEvent("7:1", 1, 1, 1_000_000_123, Sources.INPUT, Kinds.CLICK, title = "tap save \"Save\""),
                TimelineEvent("7:2", 2, 2, 1_000_001_000, Sources.NETWORK, Kinds.NETWORK_REQUEST, title = "line one\nline two"),
            ),
            zone,
        )
        assertEquals(2, lines.size)
        assertTrue(Regex("""^\d{2}:\d{2}:\d{2}\.\d{3}  input  input/click  .+  #7:1$""").matches(lines[0]), lines[0])
        assertTrue(lines[0].startsWith("13:46:40.123  "), lines[0])
        assertTrue("\n" !in lines[1] && lines[1].endsWith("  #7:2"), lines[1])
    }

    @Test
    fun `the compact form says what a gap span was`() {
        val span = pause(7, 1, 10_000).copy(gap = io.yamsergey.dta.protocol.timeline.GapSpan(DegradationCodes.UI_BACKED_OFF, 10_000, 25_000, 3))
        val line = TimelineCompact.lines(listOf(span), java.time.ZoneId.of("UTC")).single()
        assertTrue(DegradationCodes.UI_BACKED_OFF in line && "x3" in line, line)
    }

    @Test
    fun `output writes the whole range through the answer file writer, not one page`() {
        val dir = java.nio.file.Files.createTempDirectory("tl-out").toFile()
        val files = io.yamsergey.dta.daemon.files.AnswerFile(defaultDir = { dir })
        ingestBig(*(1L..40L).map { click(7, it) }.toTypedArray())
        val all = big.page(null, Int.MAX_VALUE)
        assertEquals(40, all.events.size)
        val target = TimelineOutput(files).write(null, all.events, compact = false, zone = java.time.ZoneId.of("UTC"))
        assertEquals(40, target.items)
        val lines = java.io.File(target.path).readLines()
        assertEquals(41, lines.size, "a header line, then one event per line")
        assertTrue(target.path.startsWith(dir.absolutePath) && target.path.endsWith(".jsonl"), target.path)
        assertEquals(java.io.File(target.path).length(), target.sizeBytes)
        assertEquals(40, lines.drop(1).map { io.yamsergey.dta.protocol.rpc.DtaJson.decodeFromString(TimelineEvent.serializer(), it).id }.toSet().size)
    }

    @Test
    fun `a compact output file holds the compact lines`() {
        val dir = java.nio.file.Files.createTempDirectory("tl-out").toFile()
        val files = io.yamsergey.dta.daemon.files.AnswerFile(defaultDir = { dir })
        val target = TimelineOutput(files).write(java.io.File(dir, "t.txt").path, listOf(click(7, 1), click(7, 2)), compact = true, zone = java.time.ZoneId.of("UTC"))
        assertEquals(2, target.items)
        assertEquals(java.io.File(dir, "t.txt").absolutePath, target.path)
        assertEquals(2, java.io.File(target.path).readLines().size)
    }

    /** D-214 (FR-006): the sequence file's first line is a header naming the op, and the rows follow one per line. */
    @Test
    fun `a sequence output file starts with a header naming the op`() {
        val dir = java.nio.file.Files.createTempDirectory("tl-seq").toFile()
        val files = io.yamsergey.dta.daemon.files.AnswerFile(defaultDir = { dir })
        val page = io.yamsergey.dta.protocol.timeline.SequencePage(emptyList(), 0, emptyList())
        val target = TimelineOutput(files).writeSequence(java.io.File(dir, "s.jsonl").path, page, "emulator-5554", "pkg")
        val lines = java.io.File(target.path).readLines()
        val head = io.yamsergey.dta.protocol.rpc.DtaJson.parseToJsonElement(lines.first()) as kotlinx.serialization.json.JsonObject
        assertEquals("timeline.sequence", (head["op"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("pkg", (head["app"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertTrue(head.containsKey("total") && head.containsKey("lanes"), head.keys.toString())
        assertEquals(0, target.items)
    }
}
