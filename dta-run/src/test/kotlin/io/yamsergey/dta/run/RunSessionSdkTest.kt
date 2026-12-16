package io.yamsergey.dta.run

import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** D-304: the SDK choice in a run: passed to Gradle, or left; a build that fails for want of one says what to set. */
class RunSessionSdkTest {
    @Test
    fun `a host SDK is the build's ANDROID_HOME, and a conflicting ANDROID_SDK_ROOT is emptied`() = runBlocking<Unit> {
        val h = Harness(sdk = { SdkChoice.Use(File("/the/sdk"), "host", dropSdkRoot = true) })
        assertEquals(RunOutcome.CONNECTED, h.run().outcome)
        assertEquals("/the/sdk", h.gradle.env["ANDROID_HOME"])
        assertEquals("", h.gradle.env["ANDROID_SDK_ROOT"])
    }

    @Test
    fun `a left SDK or none found passes no SDK variable, and the build runs`() = runBlocking<Unit> {
        for (choice in listOf(SdkChoice.Leave("local.properties"), SdkChoice.Unknown)) {
            val h = Harness(sdk = { choice })
            assertEquals(RunOutcome.CONNECTED, h.run().outcome)
            assertTrue("ANDROID_HOME" !in h.gradle.env && "ANDROID_SDK_ROOT" !in h.gradle.env, "${h.gradle.env}")
        }
    }

    @Test
    fun `a build that fails with SDK location not found says what to set`() = runBlocking<Unit> {
        val h = Harness(gradle = FakeGradle(exit = 1, lines = listOf(
            "FAILURE: Build failed with an exception.", "* What went wrong:",
            "SDK location not found. Define a valid SDK location with an ANDROID_HOME environment variable or by setting the sdk.dir path in your project's local.properties file.",
        )))
        val result = h.run()
        assertEquals(RunOutcome.FAILED, result.outcome)
        assertEquals(StepName.BUILD, result.failure!!.step)
        assertEquals(3, result.exitCode)
        assertTrue("sdk.dir" in result.failure!!.cause && "ANDROID_HOME" in result.failure!!.next, "${result.failure}")
    }
}
