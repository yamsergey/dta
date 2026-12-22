package io.yamsergey.dta.present.network

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Feature 079 (V1): a frame's name never loses its method: the class shrinks in the middle, then the name wraps. */
class FrameNameFitTest {
    private val measure = { s: String -> s.length * 8 }
    private val fixtures = listOf("weather-hilt", "weather-metro", "broker-koin", "channel-fixture", "plain-app")

    private val names: List<String> = fixtures.flatMap { fx ->
        File(javaClass.getResource("/canned/079/$fx/network-entries")!!.toURI()).listFiles { f -> f.name.endsWith(".json") }!!.sortedBy { it.name }.mapNotNull { f ->
            EntryDetail.of(Json.parseToJsonElement(f.readText()).jsonObject["result"] as JsonObject).initiator
        }.flatMap { v -> v.frames.filter { it.app }.map { InitiatorRows.nameOf(it) } }
    }.distinct()

    /** The method part: from the last dot of the name on (` { }` included). */
    private fun tail(name: String) = name.substringAfter('.', name)

    @Test
    fun `the fixtures give long names`() {
        assertTrue(names.size >= 30 && names.any { it.length > 40 }, "names: ${names.size}")
        assertTrue("OkHttpClientWebSocketConnectionEstablisher.establishConnection" in names && "HiltViewModelFactory.createViewModel" in names)
    }

    @Test
    fun `a name that fits stays whole`() {
        for (n in names) assertEquals(listOf(n), FrameNameFit.fit(n, measure, measure(n)), n)
    }

    @Test
    fun `a name that does not fit keeps its method whole, the class shrinks in the middle`() {
        for (n in names.filter { '.' in it }) for (room in listOf(120, 200, 240, 300, 400)) {
            if (measure(n) <= room) continue
            val lines = FrameNameFit.fit(n, measure, room)
            if (lines.size == 1) {
                assertTrue(measure(lines[0]) <= room, "$n at $room: ${lines[0]}")
                assertTrue(lines[0].endsWith(tail(n)), "$n at $room: ${lines[0]}")
                if (lines[0] != n) assertTrue("…" in lines[0].substringBefore(tail(n)), "$n at $room: ${lines[0]}")
            }
        }
        val fitted = FrameNameFit.fit("OkHttpClientWebSocketConnectionEstablisher.establishConnection", measure, 241)
        assertEquals(1, fitted.size)
        assertTrue(measure(fitted[0]) <= 241 && fitted[0].endsWith(".establishConnection") && fitted[0].startsWith("OkH") && "…" in fitted[0], fitted[0])
    }

    @Test
    fun `when even the shrunk class does not fit the name wraps, the class then the method`() {
        val n = "OkHttpClientWebSocketConnectionEstablisher.establishConnection"
        val lines = FrameNameFit.fit(n, measure, 170)
        assertEquals(2, lines.size, lines.toString())
        assertEquals("establishConnection", lines[1])
        assertTrue(lines[0].endsWith(".") && measure(lines[0]) <= 170, lines[0])
        for (n2 in names.filter { '.' in it }) for (room in listOf(60, 90, 130, 170)) {
            val l = FrameNameFit.fit(n2, measure, room)
            assertTrue(l.size in 1..2, "$n2 at $room: $l")
            l.forEach { assertTrue(measure(it) <= room, "$n2 at $room: '$it'") }
            // The method is whole unless it alone is wider than the room (then it ends in an ellipsis).
            val method = tail(n2)
            if (measure(method) <= room) assertTrue(l.last().endsWith(method), "$n2 at $room: $l")
            else assertTrue(l.last().endsWith("…"), "$n2 at $room: $l")
        }
    }

    @Test
    fun `a name with no class is cut at its end`() {
        assertEquals(listOf("PlacesScreen { }"), FrameNameFit.fit("PlacesScreen { }", measure, 200))
        val cut = FrameNameFit.fit("WeatherNavigationScreen { }", measure, 100).single()
        assertTrue(measure(cut) <= 100 && cut.endsWith("…"), cut)
    }

    @Test
    fun `a link keeps its extension and line number whole and shrinks the file name in the middle`() {
        assertEquals("ViewModels.kt:44", FrameNameFit.link("ViewModels.kt:44", measure, 200))
        val l = FrameNameFit.link("OkHttpClientWebSocketConnectionEstablisher.kt:18", measure, 200)
        assertTrue(measure(l) <= 200 && l.endsWith(".kt:18") && l.startsWith("OkHttp") && "…" in l, l)
        for (n in listOf("A.java:3", "File.kt", "DaggerWeatherApp_HiltComponents_SingletonC.java:12")) for (room in listOf(40, 90, 150, 400)) {
            val s = FrameNameFit.link(n, measure, room)
            assertTrue(measure(s) <= room || s == "…" , "$n at $room: $s")
            if (room >= 150) assertTrue(s.endsWith(n.substringAfterLast('.')), "$n at $room: $s")
        }
    }
}
