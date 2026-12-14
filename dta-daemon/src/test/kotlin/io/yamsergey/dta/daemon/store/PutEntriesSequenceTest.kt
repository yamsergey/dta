package io.yamsergey.dta.daemon.store

import io.yamsergey.dta.daemon.network.ArchiveFixtures
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/** D-272: putEntries reads the sequence once per batch; new entries still take the next numbers, a replaced one keeps its place. */
class PutEntriesSequenceTest {
    @TempDir
    lateinit var dir: File

    @Test
    fun `new entries number on from the last, a repeated or replaced one keeps its number`() {
        HostStore(DiskMedium(dir)).use { store ->
            ArchiveFixtures.fill(store, 10)
            val epoch = store.liveEpoch(ArchiveFixtures.DEVICE, ArchiveFixtures.PACKAGE)!!
            val random = Random(3)
            val a = ArchiveFixtures.entry(100, random)
            val b = ArchiveFixtures.entry(101, random)
            val c = ArchiveFixtures.entry(102, random)
            // b twice in one batch, and entry 3 of the fill replaced.
            val created = store.putEntries(epoch.id, listOf(a, b, b, ArchiveFixtures.entry(3, random), c))
            assertEquals(setOf(a.id, b.id, c.id), created)
            val all = store.entries(epoch.id)
            assertEquals(13, all.size)
            assertEquals(listOf(a.id, b.id, c.id), all.takeLast(3).map { it.id })
            // Second batch: numbering goes on without a gap.
            val d = ArchiveFixtures.entry(103, random)
            store.putEntries(epoch.id, listOf(d))
            assertEquals(listOf(a.id, b.id, c.id, d.id), store.entries(epoch.id, afterSeq = 10).map { it.id })
            assertEquals(listOf(d.id), store.entries(epoch.id, afterSeq = 13).map { it.id })
        }
    }
}
