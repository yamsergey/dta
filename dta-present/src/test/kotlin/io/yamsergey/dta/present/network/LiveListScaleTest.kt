package io.yamsergey.dta.present.network

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * NET-QRY-084 (user decision 2026-12-12: the plugin shows every row): the list holds no row limit; older pages are
 * appended until the daemon has no cursor. 100,000 rows loaded the way the tab loads them (a page of 500, then older
 * pages), then live arrivals: each step stays quick.
 */
class LiveListScaleTest {
    private fun entry(n: Int) = JsonObject(mapOf("id" to JsonPrimitive("r1-1:$n"), "timeMs" to JsonPrimitive(1_700_000_000_000L + n)))

    private fun page(from: Int, to: Int, next: String?) = JsonObject(
        buildMap {
            put("entries", JsonArray((from until to).map { entry(it) }))
            if (next != null) put("next", JsonPrimitive(next))
        },
    )

    @Test
    fun `a list of one hundred thousand rows is loaded page by page with no limit and stays quick`() {
        val total = 100_000
        val size = 500
        var list = LiveList().reduce(LiveEvent.Loaded(page(total - size, total, "c${total - size}")))
        val loadStart = System.nanoTime()
        var upTo = total - size
        while (list.older != null) {
            val from = (upTo - size).coerceAtLeast(0)
            list = list.reduce(LiveEvent.Older(page(from, upTo, if (from > 0) "c$from" else null)))
            upTo = from
        }
        val loadMs = (System.nanoTime() - loadStart) / 1_000_000
        assertEquals(total, list.rows.size, "every row is shown")
        assertNull(list.older)
        assertEquals("r1-1:0", list.rows.first().id)
        assertEquals("r1-1:${total - 1}", list.rows.last().id)

        val arriveStart = System.nanoTime()
        repeat(100) { i -> list = list.reduce(LiveEvent.Arrived(entry(total + i))) }
        val arriveMs = (System.nanoTime() - arriveStart) / 1_000_000
        assertEquals(total + 100, list.rows.size)
        assertNotNull(list.rows.last())
        println("LiveList 100k: load of ${total / size} pages ${loadMs} ms, 100 arrivals ${arriveMs} ms (${arriveMs / 100.0} ms each)")
        assertTrue(loadMs < 20_000, "loading 100k rows took $loadMs ms")
        assertTrue(arriveMs / 100.0 < 50, "an arrival took ${arriveMs / 100.0} ms")
    }
}
