package io.yamsergey.dta.present

import java.util.TimeZone

/**
 * Time text without java.time (Android below API 26 has none; this module runs in the app on the phone).
 * Epoch milliseconds in, text out: the civil date from days since 1970 (proleptic Gregorian).
 */
object Clock {
    /** `HH:mm:ss.SSS` in [zone]. */
    fun time(ms: Long, zone: TimeZone = TimeZone.getDefault()): String {
        val local = ms + zone.getOffset(ms)
        val ofDay = Math.floorMod(local, DAY)
        return "%02d:%02d:%02d.%03d".format(ofDay / 3_600_000, ofDay / 60_000 % 60, ofDay / 1000 % 60, ofDay % 1000)
    }

    /** `yyyy-MM-dd HH:mm` in [zone]. */
    fun dateTime(ms: Long, zone: TimeZone = TimeZone.getDefault()): String {
        val local = ms + zone.getOffset(ms)
        val (y, m, d) = civil(Math.floorDiv(local, DAY))
        val ofDay = Math.floorMod(local, DAY)
        return "%04d-%02d-%02d %02d:%02d".format(y, m, d, ofDay / 3_600_000, ofDay / 60_000 % 60)
    }

    /** ISO-8601 UTC as `Instant.toString` writes it: seconds, then `.SSS` only when the milliseconds are not zero. */
    fun iso(ms: Long): String {
        val (y, m, d) = civil(Math.floorDiv(ms, DAY))
        val ofDay = Math.floorMod(ms, DAY)
        val base = "%04d-%02d-%02dT%02d:%02d:%02d".format(y, m, d, ofDay / 3_600_000, ofDay / 60_000 % 60, ofDay / 1000 % 60)
        val frac = ofDay % 1000
        return if (frac == 0L) base + "Z" else base + ".%03dZ".format(frac)
    }

    private const val DAY = 86_400_000L

    /** (year, month, day) of [days] since 1970-01-01 (Howard Hinnant's civil_from_days). */
    private fun civil(days: Long): Triple<Long, Long, Long> {
        val z = days + 719_468
        val era = Math.floorDiv(z, 146_097L)
        val doe = z - era * 146_097
        val yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365
        val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        val mp = (5 * doy + 2) / 153
        val d = doy - (153 * mp + 2) / 5 + 1
        val m = if (mp < 10) mp + 3 else mp - 9
        return Triple(yoe + era * 400 + if (m <= 2) 1 else 0, m, d)
    }
}
