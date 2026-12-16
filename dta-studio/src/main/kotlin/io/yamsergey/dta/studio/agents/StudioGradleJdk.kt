package io.yamsergey.dta.studio.agents

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.Computable
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import io.yamsergey.dta.run.JdkHost
import org.jetbrains.plugins.gradle.service.GradleInstallationManager
import org.jetbrains.plugins.gradle.settings.GradleSettings
import java.io.File

/**
 * D-304 (010 FR-021): the Gradle JDK Android Studio itself builds a project with (Settings > Build, Execution, Deployment > Build Tools >
 * Gradle > Gradle JDK), through the Gradle plugin's own [GradleInstallationManager]: it resolves the setting's macros (`#JAVA_HOME`,
 * `#GRADLE_LOCAL_JAVA_HOME`, the project JDK, an SDK by name). `app_run` builds with it, so the agent's build and the IDE's can share one
 * Gradle daemon. A project that is not open here, or a setting that does not resolve, gives null: the run falls back to the environment's JDK.
 */
object StudioGradleJdk : JdkHost {
    override fun gradleJdk(project: File): File? {
        val open = openProject(project, ProjectManager.getInstance().openProjects.toList()) ?: return null
        return ApplicationManager.getApplication().runReadAction(Computable { jdkOf(open, project) })
    }

    private fun openProject(folder: File, open: List<Project>): Project? =
        open.firstOrNull { !it.isDisposed && same(it.basePath, folder.path) }

    private fun jdkOf(open: Project, folder: File): File? {
        // The linked Gradle project's own path (the build's root), else the folder asked for.
        val linked = GradleSettings.getInstance(open).linkedProjectsSettings.map { it.externalProjectPath }.firstOrNull { same(it, folder.path) } ?: folder.path
        val path = GradleInstallationManager.getInstance().getGradleJvmPath(open, linked) ?: return null
        return File(path).takeIf { it.isDirectory }
    }

    /** The same folder, whatever its spelling (symbolic links, a trailing separator). */
    internal fun same(a: String?, b: String?): Boolean =
        a != null && b != null && runCatching { File(a).canonicalFile == File(b).canonicalFile }.getOrDefault(false)
}
