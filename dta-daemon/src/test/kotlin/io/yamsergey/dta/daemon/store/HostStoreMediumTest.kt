package io.yamsergey.dta.daemon.store

import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Feature 076 A1: the store answers the same on the session medium (encrypted, in its own folder).
 * The suites below are the existing store tests, run again on a [SessionMedium]; the test in this
 * class checks what the session files hold and what the key's text shows.
 */
class HostStoreMediumTest : HostStoreTest() {
    override fun newMedium(): StoreMedium = SessionMedium(dir, SessionKey.generate())

    @Test
    fun `a seeded URL is in no file of the session folder`() {
        val seed = "SEEDURL076xQ"
        val s = HostStore(medium)
        try {
            val e = s.openEpoch(DeviceIdentity("dev1", "emulator-5554"), "io.example", InstallationInfo("1.4.0", 14, 100, "aa"), "j1", 1)
            s.putEntries(e.id, (1..300).map { HttpEntry(id = "r1-1:$it", runId = "r1-1", timeMs = it.toLong(), library = "okhttp3", method = "GET", url = "https://api.example.test/$seed/$it", state = HttpState.COMPLETE, status = 200) })
            assertEquals(300, s.entries(e.id).size)
            assertEquals(1, s.readSource(listOf(e.id), null).use { 1 })
        } finally {
            s.close()
        }
        val files = dir.walkTopDown().filter { it.isFile }.toList()
        assertTrue(files.any { it.name == "dta.db" })
        files.forEach { f ->
            val text = String(f.readBytes(), Charsets.ISO_8859_1)
            assertFalse(text.contains(seed), "${f.name} holds the seeded URL")
            assertFalse(text.contains("api.example.test"), "${f.name} holds the host")
        }
    }

    @Test
    fun `the key never shows in text`() {
        val key = SessionKey.generate()
        assertEquals("SessionKey(redacted)", key.toString())
        val medium = SessionMedium(dir, key)
        assertFalse(medium.toString().contains(key.hexForUrl()))
        val otherKey = SessionKey.generate()
        val wrong = SessionMedium(dir, otherKey)
        HostStore(medium).close()
        val e = runCatching { HostStore(wrong) }.exceptionOrNull()
        assertTrue(e != null, "a store opened with another key must fail")
        generateSequence(e) { it.cause }.forEach { t -> assertFalse(t.message.orEmpty().contains(key.hexForUrl()) || t.message.orEmpty().contains(otherKey.hexForUrl()), "message shows a key: ${t.message}") }
    }
}
