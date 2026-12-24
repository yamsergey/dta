package io.yamsergey.dta.present

import java.util.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals

/** The own time text equals what java.time writes (the module cannot use java.time itself). */
class ClockTest {
    private val utc = TimeZone.getTimeZone("UTC")
    private val plus5 = TimeZone.getTimeZone("GMT+05:30")

    @Test
    fun `iso is Instant's text`() {
        listOf(0L, 1L, 999L, 86_399_999L, 951_782_400_000L, 1_766_534_400_123L, -1L, -86_400_000L, 4_102_444_800_000L).forEach {
            assertEquals(java.time.Instant.ofEpochMilli(it).toString(), Clock.iso(it), "iso of $it")
        }
    }

    @Test
    fun `time and dateTime follow the zone`() {
        val ms = 1_766_534_405_042L
        listOf(utc, plus5).forEach { zone ->
            val at = java.time.Instant.ofEpochMilli(ms).atZone(zone.toZoneId())
            assertEquals(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss.SSS").format(at), Clock.time(ms, zone))
            assertEquals(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").format(at), Clock.dateTime(ms, zone))
        }
    }
}
