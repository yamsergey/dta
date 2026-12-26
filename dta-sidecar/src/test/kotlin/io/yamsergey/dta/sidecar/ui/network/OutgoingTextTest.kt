package io.yamsergey.dta.sidecar.ui.network

import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Text leaves the sidecar through a binder call, which takes about 1 MB: more than that goes as a file, or is refused in words. */
class OutgoingTextTest {
    @TempDir
    lateinit var dir: File

    @Test
    fun `text that fits goes in the intent and larger text goes whole into a file`() {
        assertNull(OutgoingText.fileFor(dir, "x".repeat(OutgoingText.MAX_INLINE_CHARS)))
        val large = "h".repeat(300_000) + "tail-word"
        val file = OutgoingText.fileFor(dir, large)!!
        assertEquals(dir, file.parentFile)
        assertTrue(file.name.endsWith(".txt"), file.name)
        assertEquals(large, file.readText())
    }

    @Test
    fun `text too large for the clipboard is refused with its size`() {
        assertNull(OutgoingText.copyRefusal("short"))
        assertEquals("Too large to copy (585.9 KB): use Share, which sends it as a file.", OutgoingText.copyRefusal("x".repeat(600_000), shareable = true))
        assertEquals("Too large to copy (585.9 KB).", OutgoingText.copyRefusal("x".repeat(600_000)))
    }

    @Test
    fun `nothing puts text into an intent or the clipboard without that check`() {
        val sources = File("src/main/kotlin").walk().filter { it.extension == "kt" }.map { it.name to it.readText() }.toList()
        sources.filter { "EXTRA_TEXT" in it.second && it.first != "SettingsScreen.kt" }.forEach { (name, text) -> assertTrue("OutgoingText.fileFor(" in text, name) }
        sources.filter { "setPrimaryClip" in it.second && it.first != "SettingsScreen.kt" }.forEach { (name, text) -> assertTrue("OutgoingText.copyRefusal(" in text, name) }
    }
}
