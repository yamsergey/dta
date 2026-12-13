package io.yamsergey.dta.cli.format

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Feature 057: the header says how long the capture ran on the app's main thread. */
class LayoutCostFormatTest {
    private val f = Formatters(Style.PLAIN)

    private fun capture(extra: String) =
        """{"screen":{"widthPx":100,"heightPx":100},"source":"sidekick","detail":{"requested":"composition","delivered":"composition"},"windows":[]$extra}"""

    @Test
    fun `the main-thread time is in the header`() {
        val text = f.format("layout.tree", Json.parseToJsonElement(capture(""","mainThreadMs":38""")))
        assertTrue(text.lineSequence().first().endsWith("38 ms on the app's main thread"), text)
    }

    @Test
    fun `not reported when the capture has none`() {
        val text = f.format("layout.tree", Json.parseToJsonElement(capture("")))
        assertTrue(text.lineSequence().first().endsWith("main-thread time not reported"), text)
    }

    /** D-186 (057 capture-cost contract): fields join with " · ", the capture time comes before the cost, the line ends with the cost. */
    @Test
    fun `the header joins its fields with a dot, the capture time before the cost`() {
        val text = f.format("layout.tree", Json.parseToJsonElement("""{"screen":{"widthPx":1080,"heightPx":2400,"activity":"io.x.MainActivity"},"source":"sidekick","detail":{"requested":"semantic","delivered":"semantic"},"windows":[],"mainThreadMs":8,"capture":{"taken":"2026-12-13T13:02:11Z"}}"""))
        val first = text.lineSequence().first()
        val parts = first.split(" · ")
        assertEquals(listOf("Screen 1080×2400 px", "io.x.MainActivity", "source sidekick", "detail semantic"), parts.take(4), first)
        assertTrue(Regex("""captured \d\d:\d\d:\d\d""").matches(parts[4]), first)
        assertEquals("8 ms on the app's main thread", parts[5], first)
        assertEquals(6, parts.size, first)
    }

    @Test
    fun `without a capture time or a cost the header still reads as dotted fields`() {
        val first = f.format("layout.tree", Json.parseToJsonElement(capture(""))).lineSequence().first()
        assertEquals(listOf("Screen 100×100 px", "source sidekick", "detail composition", "main-thread time not reported"), first.split(" · "), first)
    }
}

/** Feature 057: `dta layout watch` lines. */
class LayoutWatchFormatTest {
    private val f = Formatters(Style.PLAIN)

    @Test
    fun `a change names its reasons, a state its reason`() {
        val change = f.layoutChangeLine(Json.parseToJsonElement("""{"at":0,"reasons":["layout","compose"]}""") as kotlinx.serialization.json.JsonObject)
        assertTrue(change.startsWith("changed ") && change.endsWith("layout,compose"), change)
        val state = f.layoutChangeLine(Json.parseToJsonElement("""{"state":"unsupported","reason":"older DTA"}""") as kotlinx.serialization.json.JsonObject)
        assertTrue(state == "signal unsupported: older DTA", state)
    }
}
