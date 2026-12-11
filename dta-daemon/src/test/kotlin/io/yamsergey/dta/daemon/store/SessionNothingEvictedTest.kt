package io.yamsergey.dta.daemon.store

import io.yamsergey.dta.daemon.network.ArchiveFixtures
import io.yamsergey.dta.protocol.network.BodyPart
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Feature 076 FR-009: the session store is bounded by disk only; nothing is evicted. This holds far more than any
 * cache would keep (150,000 entries, 500 bodies of 64 KiB, 32 MB): every entry, and every body byte, is still there.
 */
class SessionNothingEvictedTest {
    @TempDir
    lateinit var dir: File

    @Test
    fun `every entry and every body stays in the session store`() {
        val n = 150_000
        val bodies = 500
        HostStore(SessionMedium(File(dir, "session"), SessionKey.generate())).use { s ->
            val epoch = ArchiveFixtures.fill(s, n).single()
            val expected = (0 until bodies).map { i -> ByteArray(64 * 1024) { k -> if (k < 4) (i shr (8 * k)).toByte() else ((k * 31 + i) % 251).toByte() } }
            val first = s.entries(epoch, limit = bodies)
            first.forEachIndexed { i, e -> s.putBody(epoch, e.id, BodyPart.RESPONSE, ByteArrayInputStream(expected[i])) }

            assertEquals(n, s.entryCount(epoch), "no entry evicted")
            assertNull(s.archivingStopped)
            val last = s.entries(epoch, afterSeq = (n - 3).toLong())
            assertEquals(3, last.size, "the newest entries are there")
            assertTrue(last.last().id.endsWith(":${n - 1}"), last.last().id)
            s.readSource(listOf(epoch), null).use { src -> assertEquals(n, src.count(true)) }
            first.forEachIndexed { i, e ->
                val ref = s.bodyRef(epoch, e.id, BodyPart.RESPONSE)!!
                assertEquals(64L * 1024, ref.bytes)
                assertContentEquals(expected[i], s.openBody(ref.sha256!!)!!.use { it.readBytes() }, "body $i is whole")
            }
            assertEquals(bodies, File(dir, "session/bodies").walkTopDown().count { it.isFile }, "one file per body")
            assertTrue(s.wordIndexBytes() >= 0)
        }
    }
}
