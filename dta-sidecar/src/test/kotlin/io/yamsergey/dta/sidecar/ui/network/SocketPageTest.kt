package io.yamsergey.dta.sidecar.ui.network

import io.yamsergey.dta.protocol.network.BodyInfo
import io.yamsergey.dta.protocol.network.BodyPart
import io.yamsergey.dta.protocol.network.Completeness
import io.yamsergey.dta.protocol.network.Direction
import io.yamsergey.dta.protocol.network.MessageOpcode
import io.yamsergey.dta.protocol.network.NetworkEntryDetail
import io.yamsergey.dta.protocol.network.WsConnectionEntry
import io.yamsergey.dta.protocol.network.WsMessageEntry
import io.yamsergey.dta.protocol.network.WsState
import java.util.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** D-400: a live socket's periodic read finishing between a tap and the tap's own read. */
class SocketPageTest {
    private val utc = TimeZone.getTimeZone("UTC")
    private val socket = WsConnectionEntry("r1:9", "r1", 1_766_580_000_000, "okhttp3-ws", url = "wss://example.org/live", state = WsState.OPEN, messageCount = 6000)

    private fun message(n: Int) = WsMessageEntry("m$n", "r1", 1_766_580_001_000 + n, "okhttp3-ws", connectionId = "r1:9", url = "wss://example.org/live", direction = Direction.IN,
        opcode = MessageOpcode.TEXT, payload = BodyInfo(BodyPart.MESSAGE, 1, completeness = Completeness.COMPLETE, preview = "$n"))

    /** What a read of the messages [range] (of [total]) gives the screen. */
    private fun read(range: IntRange, total: Int): EntryView {
        val detail = NetworkEntryDetail(socket.copy(messageCount = total), messages = range.map(::message), messagesBefore = range.first, messagesTruncated = total - 1 - range.last)
        val api = FakeNetworkApi(listOf<io.yamsergey.dta.protocol.network.NetworkEntry>(socket)).also { it.details["r1:9"] = detail }
        return EntryModel.load(api, "r1:9", utc)
    }

    private fun SocketPage.drawn() = view.messages.slice(window.range).map { it.id }

    @Test
    fun `a periodic read that lands while a tap reads does not take the tap's window away`() {
        val opened = read(900..999, total = 1000)
        val page = SocketPage(opened)
        assertEquals(SocketPage.Step.DRAWN, page.step(later = false))
        assertEquals("m900", page.drawn().first())
        // The periodic read starts from what is shown; then the tap asks for its own; they land in that order.
        val base = page.view
        assertEquals(SocketPage.Step.READ, page.step(later = false))
        assertFalse(page.reread(base, read(5900..5999, total = 6000)), "the tap's read is running")
        page.wider(read(700..1099, total = 6000), later = false)
        assertEquals("m850", page.drawn().first())
        assertEquals("m999", page.drawn().last())
        // One that lands after the tap's read is of what was.
        assertFalse(page.reread(base, read(5900..5999, total = 6000)))
        assertEquals(150, page.drawn().size)
    }

    @Test
    fun `with no tap reading, the periodic read is taken and the drawn count stays`() {
        val page = SocketPage(read(900..999, total = 1000))
        page.step(later = false)
        assertTrue(page.reread(page.view, read(1900..1999, total = 2000)))
        assertEquals(100, page.drawn().size)
        assertEquals("m1999", page.drawn().last())
        // A failed tap read does not hold the periodic one back.
        assertEquals(SocketPage.Step.READ, page.step(later = false))
        page.failed()
        assertTrue(page.reread(page.view, read(2900..2999, total = 3000)))
    }

    /** A tap on a live socket leaves messages after the drawn ones: the next periodic read must not drop to the latest page. */
    @Test
    fun `read back after a tap, the periodic read is made where the drawn messages are`() {
        val page = SocketPage(read(900..999, total = 1000))
        assertEquals(null, page.readAround(), "at the latest")
        page.step(later = false)
        page.step(later = false)
        page.wider(read(700..1099, total = 1200), later = false)
        assertEquals("m850", page.drawn().first())
        assertEquals("m924", page.readAround())
        // Also a read that has none of them (the latest of a fast stream) does not cut what is drawn to one page.
        assertTrue(page.reread(page.view, read(5600..5999, total = 6000)))
        assertEquals(150, page.drawn().size)
        val screen = java.io.File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/network/EntryScreen.kt").readText()
        assertTrue("around = pageFor(v).readAround()" in screen && "again(session.network, v, around = around)" in screen)
    }

    /** The Android view has no JVM harness: its wiring is read from the source. */
    @Test
    fun `the screen's two reads go through the page`() {
        val screen = java.io.File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/network/EntryScreen.kt").readText()
        assertTrue("page?.reread(old, fresh) != true" in screen)
        assertTrue(".step(later)" in screen && ".wider(wider, later)" in screen && "page?.failed()" in screen)
    }
}
