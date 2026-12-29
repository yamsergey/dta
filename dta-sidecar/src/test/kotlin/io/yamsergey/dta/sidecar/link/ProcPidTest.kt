package io.yamsergey.dta.sidecar.link

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** DELTA17: the system leaves a process that does not respond out of its list of running ones: `/proc` still has it. */
class ProcPidTest {
    private val proc = Files.createTempDirectory("proc").toFile()

    @AfterTest
    fun tearDown() { proc.deleteRecursively() }

    private fun process(pid: Int, name: String, state: String) {
        val dir = File(proc, "$pid").apply { mkdirs() }
        File(dir, "cmdline").writeText(name + "\u0000\u0000")
        File(dir, "stat").writeText("$pid (x) $state 1 2")
    }

    @Test
    fun `a stopped main process is found by its name, a dead one and a sibling are not`() {
        process(10, "com.example.fixture:dta", "S")
        process(11, "com.example.fixture", "Z")
        File(proc, "self").mkdirs()
        assertEquals(null, procPid(proc, "com.example.fixture"))
        process(12, "com.example.fixture", "T")
        assertEquals(12, procPid(proc, "com.example.fixture"))
    }
}
