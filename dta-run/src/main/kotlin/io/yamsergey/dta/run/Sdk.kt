package io.yamsergey.dta.run

import java.io.File

/** Where a host knows the Android SDK a project builds with (the IDE: the one it uses); null when it cannot say. */
fun interface SdkHost {
    fun androidSdk(project: File): File?
}

/** What a run does about the Android SDK of `gradlew` (D-304). */
sealed interface SdkChoice {
    /** Nothing is passed: the project's local.properties, or the inherited ANDROID_HOME / ANDROID_SDK_ROOT, names the SDK. */
    data class Leave(val source: String) : SdkChoice

    /** `gradlew` gets ANDROID_HOME = [home]; [dropSdkRoot]: an inherited ANDROID_SDK_ROOT that points nowhere is taken off, so the two do not conflict. */
    data class Use(val home: File, val source: String, val dropSdkRoot: Boolean = false) : SdkChoice

    /** None found: the build runs as it is (a project may get its SDK another way); if it fails for want of one, the run says what to set. */
    data object Unknown : SdkChoice
}

class SdkPolicy(
    private val host: SdkHost? = null,
    private val inherited: Map<String, String> = System.getenv(),
) {
    fun choose(project: File): SdkChoice {
        if (localSdkDir(project) != null) return SdkChoice.Leave("sdk.dir in local.properties")
        for (name in listOf("ANDROID_HOME", "ANDROID_SDK_ROOT")) {
            val value = inherited[name]?.takeIf { it.isNotBlank() }
            if (value != null && File(value).isDirectory) return SdkChoice.Leave("inherited $name")
        }
        val fromHost = runCatching { host?.androidSdk(project) }.getOrNull()?.takeIf { it.isDirectory } ?: return SdkChoice.Unknown
        // An inherited ANDROID_SDK_ROOT (pointing nowhere, or we would have left it) beside our ANDROID_HOME would be two answers: take it off.
        return SdkChoice.Use(fromHost, "the Android SDK of the IDE", dropSdkRoot = !inherited["ANDROID_SDK_ROOT"].isNullOrBlank())
    }

    /** The `sdk.dir` the project's own local.properties names (read only; never written), or null. */
    private fun localSdkDir(project: File): String? {
        val file = File(project, "local.properties").takeIf { it.isFile } ?: return null
        val properties = java.util.Properties()
        runCatching { file.inputStream().use { properties.load(it) } }
        return properties.getProperty("sdk.dir")?.takeIf { it.isNotBlank() }
    }
}
