package io.yamsergey.dta.studio.agents

import com.android.tools.idea.sdk.IdeSdks
import io.yamsergey.dta.run.SdkHost
import java.io.File

/**
 * D-304: the Android SDK Android Studio uses (Settings > Languages & Frameworks > Android SDK), through the Android plugin's own [IdeSdks]. `app_run`
 * passes it to `gradlew` as ANDROID_HOME when the project's local.properties and the environment name no SDK; a project's own `sdk.dir`
 * is never overridden, and local.properties is never written. No SDK set up in the IDE gives null.
 */
object StudioAndroidSdk : SdkHost {
    override fun androidSdk(project: File): File? = IdeSdks.getInstance().androidSdkPath?.takeIf { it.isDirectory }
}
