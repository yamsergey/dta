package io.yamsergey.dta.run

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** T018: the wrapper as a process, with a fake gradlew. */
class ProcessGradleRunnerTest {
    private fun project(script: String): File = Files.createTempDirectory("dta-gradlew").toFile().apply {
        File(this, "gradlew").apply { writeText("#!/bin/sh\n$script\n"); setExecutable(true) }
    }

    @Test
    fun `lines, the log, the arguments, the environment and the exit code`() = runBlocking<Unit> {
        val dir = project("""echo "args: $*"; echo "serial: ${'$'}ANDROID_SERIAL"; echo "> Task :app:installDebug" 1>&2; exit 3""")
        val log = File(dir, "logs/run.log")
        val lines = mutableListOf<String>()
        val code = ProcessGradleRunner().run(dir, listOf("--console=plain", "dtaRun"), mapOf("ANDROID_SERIAL" to "emulator-5554"), log) { lines += it }
        assertEquals(3, code)
        assertEquals(listOf("args: --console=plain dtaRun", "serial: emulator-5554", "> Task :app:installDebug"), lines)
        assertEquals(lines, log.readLines(), "stdout and stderr both go to the log")
    }

    @Test
    fun `cancelling the run stops Gradle`() = runBlocking<Unit> {
        val dir = project("echo started; sleep 30; echo never")
        val lines = mutableListOf<String>()
        val job = launch { ProcessGradleRunner().run(dir, emptyList(), emptyMap(), File(dir, "log")) { lines += it } }
        while (lines.isEmpty()) delay(20)
        val start = System.nanoTime()
        job.cancel()
        job.join()
        assertTrue((System.nanoTime() - start) / 1_000_000 < 5_000, "cancelled promptly")
        delay(200)
        assertEquals(listOf("started"), lines)
    }

    /** D-304: a build started from an environment with no JAVA_HOME and a PATH without java: what `gradlew` gets is what the run says. */
    private fun printsJavaHome(inherited: Map<String, String>, env: Map<String, String>): List<String> = runBlocking {
        val dir = project("""echo "JAVA_HOME=[${'$'}{JAVA_HOME-unset}]"; echo "PATH=${'$'}PATH"""")
        val lines = mutableListOf<String>()
        ProcessGradleRunner(inherited).run(dir, emptyList(), env, File(dir, "log")) { lines += it }
        lines
    }

    @Test
    fun `the build starts from the inherited environment only - no JAVA_HOME of the test's own, the PATH as given`() {
        val lines = printsJavaHome(mapOf("PATH" to "/usr/bin:/bin"), emptyMap())
        assertEquals(listOf("JAVA_HOME=[unset]", "PATH=/usr/bin:/bin"), lines)
    }

    @Test
    fun `a JAVA_HOME of the run is the build's, over an inherited one`() {
        assertEquals("JAVA_HOME=[/the/jdk]", printsJavaHome(mapOf("PATH" to "/bin", "JAVA_HOME" to "/inherited"), mapOf("JAVA_HOME" to "/the/jdk")).first())
    }

    @Test
    fun `an empty value of the run takes an inherited variable off`() {
        assertEquals("JAVA_HOME=[unset]", printsJavaHome(mapOf("PATH" to "/bin", "JAVA_HOME" to "/inherited-bad"), mapOf("JAVA_HOME" to "")).first())
    }
}
