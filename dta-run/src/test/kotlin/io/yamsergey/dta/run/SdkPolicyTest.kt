package io.yamsergey.dta.run

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** D-304: the order in which a run chooses the Android SDK of `gradlew`. */
class SdkPolicyTest {
    private fun tmp(): File = Files.createTempDirectory("dta-sdk").toFile()
    private val project = tmp()
    private val sdk = tmp()

    private fun policy(host: File? = null, vararg env: Pair<String, String>, hostThrows: Boolean = false) =
        SdkPolicy(SdkHost { if (hostThrows) error("no Android plugin") else host }, mapOf("PATH" to "/bin") + env)

    private fun localProperties(text: String) = File(project, "local.properties").apply { writeText(text) }

    @Test
    fun `a local properties with sdk dir is left alone, whatever the host and the environment say`() {
        localProperties("sdk.dir=/somewhere/sdk\n")
        assertEquals(SdkChoice.Leave("sdk.dir in local.properties"), policy(sdk, "ANDROID_HOME" to "/other").choose(project))
    }

    @Test
    fun `a local properties without sdk dir does not name an SDK, and an empty sdk dir neither`() {
        localProperties("org.gradle.jvmargs=-Xmx2g\n")
        assertEquals(sdk, (policy(sdk).choose(project) as SdkChoice.Use).home)
        localProperties("sdk.dir=\n")
        assertEquals(sdk, (policy(sdk).choose(project) as SdkChoice.Use).home)
    }

    @Test
    fun `an inherited ANDROID_HOME or ANDROID_SDK_ROOT that is a folder is left as it is`() {
        val there = tmp()
        assertEquals(SdkChoice.Leave("inherited ANDROID_HOME"), policy(sdk, "ANDROID_HOME" to there.path).choose(project))
        assertEquals(SdkChoice.Leave("inherited ANDROID_SDK_ROOT"), policy(sdk, "ANDROID_SDK_ROOT" to there.path).choose(project))
    }

    @Test
    fun `the host's SDK is passed as ANDROID_HOME, and an inherited ANDROID_SDK_ROOT that points nowhere is taken off so the two do not conflict`() {
        val plain = policy(sdk).choose(project) as SdkChoice.Use
        assertEquals(sdk, plain.home); assertFalse(plain.dropSdkRoot)
        val withBadRoot = policy(sdk, "ANDROID_SDK_ROOT" to "/gone", "ANDROID_HOME" to "/also-gone").choose(project) as SdkChoice.Use
        assertEquals(sdk, withBadRoot.home); assertTrue(withBadRoot.dropSdkRoot)
    }

    @Test
    fun `nothing found, a host that fails, or a host SDK that is not a folder - the build runs as it is`() {
        assertEquals(SdkChoice.Unknown, policy().choose(project))
        assertEquals(SdkChoice.Unknown, policy(hostThrows = true).choose(project))
        assertEquals(SdkChoice.Unknown, policy(File("/no/such/sdk")).choose(project))
    }

    @Test
    fun `local properties is never written - unchanged bytes and time, and not created when there is none`() {
        val file = localProperties("sdk.dir=/somewhere\nfoo=bar\n")
        val before = file.readBytes(); val time = file.lastModified()
        policy(sdk).choose(project); policy(sdk, "ANDROID_HOME" to "/x").choose(project)
        assertEquals(before.toList(), file.readBytes().toList()); assertEquals(time, file.lastModified())
        file.delete()
        policy(sdk).choose(project)
        assertFalse(File(project, "local.properties").exists())
    }
}
