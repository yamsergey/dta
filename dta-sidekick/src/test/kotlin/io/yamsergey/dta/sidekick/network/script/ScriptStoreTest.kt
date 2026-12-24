package io.yamsergey.dta.sidekick.network.script

import io.yamsergey.dta.protocol.network.ScriptOrigin
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ScriptStoreTest {

    @TempDir
    lateinit var dir: File

    private fun script(id: String, source: String = "function onRequest(r) {}", enabled: Boolean = true, origin: ScriptOrigin = ScriptOrigin.USER) =
        StoredScript(id, "name $id", origin, enabled, source, installedAtMs = 42)

    @Test
    fun `saved scripts load back in the saved order with name, origin, enabled state and install time`() {
        val store = ScriptStore(dir)
        assertTrue(store.save(script("a")))
        assertTrue(store.save(script("b", enabled = false, origin = ScriptOrigin.RULE)))
        assertTrue(store.saveOrder(listOf("b", "a")))
        val loaded = ScriptStore(dir).load()
        assertEquals(listOf("b", "a"), loaded.map { it.id })
        assertEquals(script("b", enabled = false, origin = ScriptOrigin.RULE), loaded[0])
        assertEquals(script("a"), loaded[1])
    }

    @Test
    fun `one file per script plus an index`() {
        val store = ScriptStore(dir)
        store.save(script("a"))
        store.saveOrder(listOf("a"))
        assertEquals(listOf("a.js", "a.json", "index.json"), File(dir, "scripts").list()!!.sorted())
    }

    @Test
    fun `nothing saved loads nothing`() {
        assertEquals(emptyList(), ScriptStore(dir).load())
    }

    @Test
    fun `a script missing from the index is not loaded, a script missing its files is skipped`() {
        val store = ScriptStore(dir)
        store.save(script("a"))
        store.save(script("b"))
        store.saveOrder(listOf("a", "ghost"))
        assertEquals(listOf("a"), store.load().map { it.id })
    }

    @Test
    fun `remove deletes one script, clear deletes all`() {
        val store = ScriptStore(dir)
        store.save(script("a")); store.save(script("b")); store.saveOrder(listOf("a", "b"))
        store.remove("a")
        store.saveOrder(listOf("b"))
        assertEquals(listOf("b"), store.load().map { it.id })
        store.clear()
        assertEquals(emptyList(), store.load())
        assertTrue(File(dir, "scripts").listFiles().isNullOrEmpty())
    }

    @Test
    fun `an unusable location cannot persist`() {
        val notADir = File(dir, "file").apply { writeText("x") }
        val store = ScriptStore(notADir)
        assertFalse(store.save(script("a")))
        assertFalse(store.saveOrder(listOf("a")))
        assertEquals(emptyList(), store.load())
    }

    @Test
    fun `no location at all cannot persist`() {
        assertFalse(ScriptStore(null).save(script("a")))
    }
}
