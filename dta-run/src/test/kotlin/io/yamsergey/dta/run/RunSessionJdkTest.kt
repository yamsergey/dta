package io.yamsergey.dta.run

import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** D-304: the JDK choice in a run: passed to Gradle, or the run fails at once saying what to set. */
class RunSessionJdkTest {
    private fun harness(choice: JdkChoice) = Harness(jdk = { choice })

    @Test
    fun `a chosen JDK is the build's JAVA_HOME`() = runBlocking<Unit> {
        val h = harness(JdkChoice.Use(File("/the/jdk"), "host"))
        assertEquals(RunOutcome.CONNECTED, h.run().outcome)
        assertEquals("/the/jdk", h.gradle.env["JAVA_HOME"])
    }

    @Test
    fun `a java on PATH is left to gradlew - no JAVA_HOME, a bad inherited one taken off`() = runBlocking<Unit> {
        val a = harness(JdkChoice.Wrapper("path")); a.run()
        assertEquals(null, a.gradle.env["JAVA_HOME"])
        val b = harness(JdkChoice.Wrapper("path", dropJavaHome = true)); b.run()
        assertEquals("", b.gradle.env["JAVA_HOME"], "an empty value takes it off")
    }

    @Test
    fun `no JDK - the run fails in the resolve step with what was tried and what to set, and Gradle never starts`() = runBlocking<Unit> {
        val h = harness(JdkChoice.Missing("no JDK: JAVA_HOME is not set, PATH has no working java", "Set JAVA_HOME to a JDK"))
        val result = h.run()
        assertEquals(RunOutcome.FAILED, result.outcome)
        assertEquals(StepName.RESOLVE, result.failure!!.step)
        assertTrue("JAVA_HOME is not set" in result.failure!!.cause && "Set JAVA_HOME" in result.failure!!.next, "${result.failure}")
        assertEquals(0, h.gradle.runs)
    }
}
