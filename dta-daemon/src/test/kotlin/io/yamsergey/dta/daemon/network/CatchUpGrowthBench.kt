package io.yamsergey.dta.daemon.network

import io.yamsergey.dta.daemon.store.DiskMedium
import io.yamsergey.dta.daemon.store.HostStore
import io.yamsergey.dta.daemon.store.SessionKey
import io.yamsergey.dta.daemon.store.SessionMedium
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.random.Random
import kotlin.test.Test

/** D-272: what one catch-up page (putEntries, setPending, setCursor as HostIndex.sync does) costs as the store grows. DTA_BENCH=100000,500000 */
class CatchUpGrowthBench {
    @TempDir
    lateinit var dir: File

    @Test
    fun `catch-up page cost by store size`() {
        val sizes = System.getenv("DTA_BENCH")?.split(',')?.map { it.trim().toInt() }
        assumeTrue(sizes != null)
        for (session in listOf(false, true)) for (n in sizes!!) {
            val root = File(dir, "s$session-$n")
            val medium = if (session) SessionMedium(root, SessionKey.generate()) else DiskMedium(root)
            HostStore(medium).use { store ->
                ArchiveFixtures.fill(store, n)
                val epoch = store.liveEpoch(ArchiveFixtures.DEVICE, ArchiveFixtures.PACKAGE)!!
                val random = Random(7)
                val pages = (n until n + 20_000).chunked(500).map { ch ->
                    val t = System.nanoTime()
                    val entries = ch.map { ArchiveFixtures.entry(it, random) }
                    store.putEntries(epoch.id, entries)
                    entries.forEach { store.setPending(epoch.id, it.id, emptyList()) }
                    store.setCursor(ArchiveFixtures.DEVICE, ArchiveFixtures.PACKAGE, ArchiveFixtures.JOURNAL, "0:${ch.last()}", entries.last().id)
                    (System.nanoTime() - t) / 1_000_000
                }
                println("CATCHUP session=$session n=$n pages(ms) first=${pages.first()} median=${pages.sorted()[pages.size / 2]} last=${pages.last()} total=${pages.sum()}")
            }
        }
    }
}
