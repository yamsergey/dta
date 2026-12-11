package io.yamsergey.dta.daemon.network

import io.yamsergey.dta.daemon.store.DeviceIdentity
import io.yamsergey.dta.daemon.store.DiskMedium
import io.yamsergey.dta.daemon.store.HostStore
import io.yamsergey.dta.daemon.store.SessionKey
import io.yamsergey.dta.daemon.store.SessionMedium
import io.yamsergey.dta.protocol.network.NetworkFilter
import io.yamsergey.dta.protocol.network.NetworkQuery
import io.yamsergey.dta.protocol.network.Order
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Feature 076 B4 (SC-002, FR-002): the same 500 queries answer identically from the session store and
 * from history on disk. Both hold the same fixture; the word index is written in one phase of the run
 * and not in the other, so answers by index and by reading rows are both compared.
 */
class StorageMediaParityTest {
    @TempDir
    lateinit var dir: File

    private val n = 8_000

    private val terms = listOf(
        "tick", "item-12", "item-1234-0", "\"symbol S7\"", "price 4242", "S3", "-body:tick", "nowhere-xyz", "items/5", "api.example.test",
        "host:api.example.test", "method:POST", "method:GET", "status:404", "status:4xx", "status:200", "kind:ws-message", "kind:http", "dir:sent", "dir:received",
        "body:item-12", "body:/item-1\\d+-0/", "resp:item-9", "url:items/5", "header:Accept", "mime:json", "conn:r1-1:5000",
    )

    private fun queries(): List<NetworkQuery> {
        val r = Random(2026_12_10)
        return (0 until 500).map {
            // One value per key (the query line refuses a key given twice).
            val picked = (0 until r.nextInt(0, 4)).map { terms[r.nextInt(terms.size)] }.distinctBy { t -> t.removePrefix("-").substringBefore(':', t).takeIf { ':' in t } ?: t }
            val q = picked.joinToString(" ")
            NetworkQuery(
                limit = r.nextInt(1, 60), q = q.ifEmpty { null }, archive = r.nextBoolean(),
                order = if (r.nextInt(4) == 0) Order.OLDEST_FIRST else Order.NEWEST_FIRST,
                filter = if (r.nextInt(5) == 0 && "status:" !in q) NetworkFilter(status = listOf("4xx", "200", "404").random(r)) else null,
            )
        }
    }

    private class Side(val name: String, val store: HostStore) {
        lateinit var host: HostIndex
    }

    private fun side(name: String, store: HostStore): Side {
        ArchiveFixtures.fill(store, 8_000)
        val last = ArchiveFixtures.lastRecord(store)
        return Side(name, store).also { s ->
            s.host = HostIndex(store, DeviceIdentity(ArchiveFixtures.DEVICE, "emulator-5554"), ArchiveFixtures.PACKAGE) { ArchiveFixtures.ReadThrough(8_000, last) }
        }
    }

    @Test
    fun `500 generated queries answer the same from the session store and from disk`() = runBlocking<Unit> {
        val disk = side("disk", HostStore(DiskMedium(File(dir, "disk"))))
        val session = side("session", HostStore(SessionMedium(File(dir, "session"), SessionKey.generate())))
        try {
            val qs = queries()
            var compared = 0
            var nonEmpty = 0
            suspend fun compare(range: IntRange) { for (i in range) {
                val a = disk.host.list(qs[i])
                val b = session.host.list(qs[i])
                assertEquals(a.entries.map { it.id }, b.entries.map { it.id }, "query $i ${qs[i]}")
                assertEquals(a.next, b.next, "next of query $i ${qs[i]}")
                assertEquals(a.coverage.searched, b.coverage.searched, "searched of query $i ${qs[i]}")
                assertEquals(a.matches, b.matches, "matches of query $i ${qs[i]}")
                compared++
                if (a.entries.isNotEmpty()) nonEmpty++
            }
            }
            // The first 250 before the word index is written, the rest after it is whole.
            compare(0 until 250)
            listOf(disk, session).forEach { s -> while (s.host.indexWords() > 0) Unit }
            compare(250 until 500)
            assertEquals(500, compared)
            assertTrue(nonEmpty > 150, "the queries find things: $nonEmpty of 500 had rows")
            assertEquals(disk.host.history().device == null, session.host.history().device == null)
        } finally {
            disk.store.close(); session.store.close()
        }
    }
}
