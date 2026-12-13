package io.yamsergey.dta.daemon.store

import io.yamsergey.dta.protocol.network.BodyInfo
import io.yamsergey.dta.protocol.network.BodyPart
import io.yamsergey.dta.protocol.network.Completeness
import io.yamsergey.dta.protocol.network.EpochCloseReason
import io.yamsergey.dta.protocol.network.Header
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** D-206 (076, case PLUGIN-043): after "Delete history on disk" no byte of the deleted history is left in any file of the store: not in the database, its log, nor a body file. */
class DeleteLeavesNoBytesTest {
    @TempDir
    lateinit var tmp: File

    private val seeds = listOf("SEED-AUTH-Bearer-d206", "SEED-COOKIE-d206", "SEED-URL-d206", "SEED-BODY-d206", "SEED-PARTIAL-d206")

    private fun scan(dir: File): Map<String, List<String>> {
        val found = seeds.associateWith { mutableListOf<String>() }
        dir.walkTopDown().filter { it.isFile }.forEach { f ->
            val text = String(f.readBytes(), Charsets.ISO_8859_1)
            seeds.forEach { if (text.contains(it)) found.getValue(it) += f.name }
        }
        return found.filterValues { it.isNotEmpty() }
    }

    @Test
    fun `deleting closed history leaves no seeded byte in any file of the store`() {
        val root = File(tmp, "store")
        val store = HostStore(root)
        val e = store.openEpoch(DeviceIdentity("dev1", "emulator-5554", "Pixel"), "io.example", InstallationInfo("1.0", 1, 1, "aa"), "j1", 1)
        store.putEntries(e.id, (0 until 200).map { k ->
            HttpEntry(
                "r1-1:$k", "r1-1", k.toLong(), "okhttp3", method = "POST", url = "https://api.example.test/SEED-URL-d206/$k", state = HttpState.COMPLETE, status = 200,
                requestHeaders = listOf(Header("Authorization", "SEED-AUTH-Bearer-d206-$k"), Header("Cookie", "SEED-COOKIE-d206=$k")),
                requestBody = BodyInfo(BodyPart.REQUEST, 40, completeness = Completeness.COMPLETE, preview = "SEED-BODY-d206 $k"),
            )
        })
        store.putBody(e.id, "r1-1:1", BodyPart.RESPONSE, ByteArrayInputStream(ByteArray(20_000) { "SEED-BODY-d206".toByteArray()[it % 14] }))
        store.partial(e.id, "r1-1:2", BodyPart.RESPONSE).append(ByteArray(5_000) { "SEED-PARTIAL-d206".toByteArray()[it % 17] })
        store.closeEpoch(e.id, 10, EpochCloseReason.CLEARED, 0)
        assertTrue(scan(root).isNotEmpty(), "precondition: the seeds are in the store's files before the delete")

        val removed = store.delete(DeleteTarget.ClosedBefore(Long.MAX_VALUE))
        assertEquals(1, removed.epochs)
        assertEquals(emptyMap(), scan(root), "bytes of the deleted history are left in these files")
        store.close()
        assertEquals(emptyMap(), scan(root), "and after the store is closed")
    }

    /** D-206 (011 FR-018): every archive delete wipes, not only the whole one: one epoch of two goes, its bytes with it, the other stays whole. */
    @Test
    fun `deleting one epoch leaves none of its bytes and keeps the other epoch`() {
        val root = File(tmp, "partial-delete")
        val store = HostStore(root)
        fun epoch(device: String, marker: String, closedMs: Long): String {
            val e = store.openEpoch(DeviceIdentity(device, "emulator-$device", "Pixel"), "io.example", InstallationInfo("1.0", 1, 1, "aa"), "j-$device", 1)
            store.putEntries(e.id, (0 until 100).map { k ->
                HttpEntry(
                    "r1-1:$k", "r1-1", k.toLong(), "okhttp3", method = "GET", url = "https://api.example.test/$marker/$k", state = HttpState.COMPLETE, status = 200,
                    requestHeaders = listOf(Header("Authorization", "$marker-token-$k")),
                )
            })
            store.putBody(e.id, "r1-1:1", BodyPart.RESPONSE, ByteArrayInputStream(ByteArray(10_000) { "$marker-body".toByteArray()[it % ("$marker-body".length)] }))
            store.closeEpoch(e.id, closedMs, EpochCloseReason.CLEARED, 0)
            return e.id
        }
        val gone = epoch("dev1", "GONE-d206", 10)
        val kept = epoch("dev2", "KEPT-d206", 20)
        fun has(marker: String) = root.walkTopDown().filter { it.isFile }.any { String(it.readBytes(), Charsets.ISO_8859_1).contains(marker) }
        assertTrue(has("GONE-d206") && has("KEPT-d206"), "precondition")
        store.delete(DeleteTarget.Epoch(gone))
        assertEquals(false, has("GONE-d206"), "no byte of the deleted epoch is left in any file")
        assertTrue(has("KEPT-d206"), "the other epoch is untouched")
        assertTrue(store.hasEpoch(kept))
        store.close()
        assertEquals(false, has("GONE-d206"))
    }
}
