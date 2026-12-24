package io.yamsergey.dta.cli

import io.yamsergey.dta.cli.format.Formatters
import io.yamsergey.dta.cli.format.Style
import io.yamsergey.dta.protocol.network.ScriptOrigin
import io.yamsergey.dta.testing.TestDaemon
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Spec 081 T007: `dta network script list|set --name --origin --id|enable --off|remove|clear --origin` against the daemon's script list. */
class CliScriptListTest {
    private val daemon = TestDaemon()
    private val outBytes = ByteArrayOutputStream()
    private val errBytes = ByteArrayOutputStream()
    private val out = PrintStream(outBytes, true)
    private val err = PrintStream(errBytes, true)
    private val stdout get() = outBytes.toString()
    private val stderr get() = errBytes.toString()

    @AfterTest
    fun close() = daemon.close()

    private fun dta(vararg args: String): Int {
        val runner = Runner(connect = { daemon.connect() }, existing = { null }, out = out, err = err, formatters = { Formatters(Style.PLAIN) })
        return Cli(runner = runner::run, mcp = { 0 }, out = out, err = err, cwd = File("/work")).run(arrayOf(*args))
    }

    private fun script(name: String, source: String): File = File.createTempFile(name, ".js").apply { writeText(source); deleteOnExit() }

    @Test
    fun `set adds a script named by --name, or by its file, with the origin and id it is given`() {
        val file = script("auth", "function onRequest(r) {}")
        assertEquals(0, dta("network", "script", "set", file.path, "--name", "auth header"), stderr)
        assertEquals(Triple("auth header", "USER", null), daemon.ops.scriptSetCalls.single())
        val id = daemon.ops.scripts.single().id
        assertTrue("\"auth header\"" in stdout && "(user)" in stdout, stdout)

        assertEquals(0, dta("network", "script", "set", file.path, "--name", "Delay", "--origin", "rule"), stderr)
        assertEquals(Triple("Delay", "RULE", null), daemon.ops.scriptSetCalls.last())
        assertEquals(0, dta("network", "script", "set", file.path, "--name", "auth header 2", "--id", id), stderr)
        assertEquals(Triple("auth header 2", "USER", id), daemon.ops.scriptSetCalls.last())
        assertEquals(2, daemon.ops.scripts.size, "set with an id replaces: no third script")

        assertEquals(0, dta("network", "script", "set", file.path), stderr)
        assertEquals(file.name, daemon.ops.scriptSetCalls.last().first, "without --name the file's name")
    }

    @Test
    fun `list prints the scripts in run order with origin, state and hits, and says when there are none`() {
        assertEquals(0, dta("network", "script", "list"), stderr)
        assertTrue("No network scripts" in stdout, stdout)
        daemon.ops.scripts = listOf(
            io.yamsergey.dta.protocol.network.ScriptInfo("u1", "auth.js", ScriptOrigin.USER, persisted = true, changes = 2),
            io.yamsergey.dta.protocol.network.ScriptInfo("r1", "Delay 1.5 s · /weather/places", ScriptOrigin.RULE, enabled = false, persisted = true),
        )
        outBytes.reset()
        assertEquals(0, dta("network", "script", "list"), stderr)
        val lines = stdout.trim().lines()
        assertEquals("2 scripts · 1 on", lines[0])
        assertEquals("1. u1  \"auth.js\"  user  on  2 hits", lines[1])
        assertEquals("2. r1  \"Delay 1.5 s · /weather/places\"  rule  off  no hits", lines[2])
    }

    @Test
    fun `enable turns one script on or, with --off, off, and remove and clear say how many went`() {
        daemon.ops.scripts = listOf(
            io.yamsergey.dta.protocol.network.ScriptInfo("u1", "a", ScriptOrigin.USER),
            io.yamsergey.dta.protocol.network.ScriptInfo("r1", "b", ScriptOrigin.RULE),
            io.yamsergey.dta.protocol.network.ScriptInfo("r2", "c", ScriptOrigin.RULE),
        )
        assertEquals(0, dta("network", "script", "enable", "u1", "--off"), stderr)
        assertEquals(false, daemon.ops.scripts.single { it.id == "u1" }.enabled)
        assertTrue("u1" in stdout && " off" in stdout, stdout)
        assertEquals(0, dta("network", "script", "enable", "u1"), stderr)
        assertEquals(true, daemon.ops.scripts.single { it.id == "u1" }.enabled)

        outBytes.reset()
        assertEquals(0, dta("network", "script", "remove", "r1"), stderr)
        assertEquals("Network script removed.", stdout.trim())
        outBytes.reset()
        assertEquals(0, dta("network", "script", "remove", "r1"), stderr)
        assertEquals("No network script with that id.", stdout.trim())

        outBytes.reset()
        assertEquals(0, dta("network", "script", "clear", "--origin", "rule"), stderr)
        assertEquals("Removed 1 network script.", stdout.trim())
        assertEquals(listOf("u1"), daemon.ops.scripts.map { it.id })
        outBytes.reset()
        assertEquals(0, dta("network", "script", "clear"), stderr)
        assertEquals("Removed 1 network script.", stdout.trim())
        outBytes.reset()
        assertEquals(0, dta("network", "script", "clear"), stderr)
        assertEquals("No network scripts to remove.", stdout.trim())
    }
}
