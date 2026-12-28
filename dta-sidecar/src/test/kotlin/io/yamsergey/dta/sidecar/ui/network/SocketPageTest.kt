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

    /** "Earlier messages (26)" with thousands earlier: the count is of all of them, loaded or not. */
    @Test
    fun `the earlier and later buttons count every message before and after the drawn ones`() {
        val page = SocketPage(read(900..999, total = 6000))
        val window = page.window
        assertEquals(950, window.earlier(page.view.messagesBefore), "50 loaded and not drawn, 900 not loaded")
        assertEquals(5000, window.later(page.view.messagesAfter))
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

    /** A socket that goes on writing: its reads answer a window of what it has now, as the app does. */
    private inner class Live(var total: Int) {
        private val base = FakeNetworkApi(listOf<io.yamsergey.dta.protocol.network.NetworkEntry>(socket))
        val api = object : io.yamsergey.dta.sidecar.link.NetworkApi by base {
            override fun entry(id: String, around: String?, limit: Int?): NetworkEntryDetail {
                val take = minOf(limit ?: 1000, 1000, total)
                val start = if (around == "end" || around == null) total - take else (around.removePrefix("m").toInt() - take / 2).coerceIn(0, total - take)
                return NetworkEntryDetail(socket.copy(messageCount = total), messages = (start until start + take).map(::message), messagesBefore = start, messagesTruncated = total - start - take)
            }
        }
        val page = SocketPage(EntryModel.load(api, "r1:9", utc))
        fun tap(later: Boolean) { if (page.step(later) == SocketPage.Step.READ) page.wider(EntryModel.more(api, page.view, utc, later), later) }
        fun tick(arrived: Int) {
            total += arrived
            val base = page.view
            assertTrue(page.reread(base, EntryModel.again(api, base, utc, page.readAround())))
        }
        val first get() = page.drawn().first().removePrefix("m").toInt()
        val last get() = page.drawn().last().removePrefix("m").toInt()
    }

    /** D-410: on a live socket every "Earlier" moves a whole page back, to the oldest message. */
    @Test
    fun `Earlier always reaches older messages while the socket writes`() {
        val live = Live(total = 3000)
        var taps = 0
        while (live.first > 0) {
            val before = live.first
            live.tap(later = false)
            assertEquals(maxOf(0, before - 50), live.first, "tap ${++taps}")
            live.tick(arrived = 23)
            assertEquals(maxOf(0, before - 50), live.first, "the periodic read after tap $taps")
            assertTrue(live.page.window.range.count() <= 400, "drawn ${live.page.window.range.count()}")
        }
    }

    @Test
    fun `Later brings the newest back, and then they are followed again`() {
        val live = Live(total = 3000)
        repeat(20) { live.tap(later = false); live.tick(arrived = 5) }
        assertTrue(live.last < live.total - 1, "the newest were let go")
        repeat(40) { live.tap(later = true) }
        assertEquals(live.total - 1, live.last)
        live.tick(arrived = 70)
        assertEquals(live.total - 1, live.last, "followed again")
    }

    /** Going "Earlier" stops following even while the newest is still drawn: what was opened does not scroll away. */
    @Test
    fun `after Earlier the messages drawn do not give way to new ones`() {
        val live = Live(total = 100)
        live.tick(arrived = 200)
        assertEquals(299, live.last, "followed while untouched")
        live.tap(later = false)
        val from = live.first
        live.tick(arrived = 500)
        assertEquals(from, live.first)
    }

    /** D-425: at the head of a busy socket the opened row's messages left the page with the next read. */
    @Test
    fun `a row opened at the head stays through the next reads`() {
        val page = SocketPage(read(900..999, total = 1000))
        val opened = page.drawn()
        // A periodic read of the latest is under way when the row is tapped; it holds none of what is drawn.
        val base = page.view
        page.hold()
        assertFalse(page.reread(base, read(1900..1999, total = 2000)), "a read of the latest does not replace the held rows")
        assertEquals(opened, page.drawn())
        // The next one is asked around what is drawn.
        assertEquals("m974", page.readAround())
        assertTrue(page.reread(page.view, read(924..1023, total = 3000)))
        assertEquals(opened, page.drawn())
    }

    @Test
    fun `closing the row follows the newest again`() {
        val page = SocketPage(read(900..999, total = 1000))
        page.hold()
        assertTrue(page.reread(page.view, read(924..1023, total = 3000)))
        page.release()
        assertEquals("end", page.readAround())
        assertTrue(page.reread(page.view, read(2900..2999, total = 3000)))
        assertEquals("m2999", page.drawn().last())
        assertEquals(null, page.readAround())
    }

    @Test
    fun `closing a row opened in history leaves the page where it was`() {
        val page = SocketPage(read(900..999, total = 1000))
        page.step(later = false)
        val drawn = page.drawn()
        page.hold()
        page.release()
        assertFalse(page.following)
        assertEquals(drawn, page.drawn())
    }

    @Test
    fun `the screen holds the page while a row is open`() {
        val screen = java.io.File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/network/EntryScreen.kt").readText()
        assertTrue(".hold()" in screen && ".release()" in screen)
    }
}
