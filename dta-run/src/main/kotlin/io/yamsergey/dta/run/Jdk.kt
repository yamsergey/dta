package io.yamsergey.dta.run

import java.io.File

/** Where a host knows the JDK a project builds with (the IDE: the Gradle JDK it uses for that project); null when it cannot say. */
fun interface JdkHost {
    fun gradleJdk(project: File): File?
}

/** What a run does about the JDK of `gradlew` (D-304). */
sealed interface JdkChoice {
    /** `gradlew` gets JAVA_HOME = [home]; [source] says where it came from. */
    data class Use(val home: File, val source: String) : JdkChoice

    /** `gradlew` finds a working java on PATH; [dropJavaHome]: the inherited JAVA_HOME is not a JDK and is taken off. */
    data class Wrapper(val source: String, val dropJavaHome: Boolean = false) : JdkChoice

    /** Nothing to build with: [reason] says what was tried, [next] what to set. */
    data class Missing(val reason: String, val next: String) : JdkChoice
}

/**
 * The JDK of `gradlew` (D-304, 010 FR-021), as a function of the project: the host's Gradle JDK for it (the IDE: the one its own build uses,
 * so both can share a Gradle daemon); else an inherited JAVA_HOME that has bin/java; else a java on PATH that runs (left to the wrapper:
 * /usr/bin/java on macOS exists with no JDK installed, so its presence proves nothing); else the JDK DTA itself runs on, if it has javac;
 * else nothing, and the run says what to set.
 */
class JdkPolicy(
    private val host: JdkHost? = null,
    private val inherited: Map<String, String> = System.getenv(),
    private val javaHome: String? = System.getProperty("java.home"),
    private val onPath: (Map<String, String>) -> Boolean = { javaOnPathRuns(it) },
) {
    fun choose(project: File): JdkChoice {
        val fromHost = runCatching { host?.gradleJdk(project) }.getOrNull()
        if (fromHost != null && hasJava(fromHost)) return JdkChoice.Use(fromHost, "the Gradle JDK of the IDE for this project")
        val env = inherited["JAVA_HOME"]?.takeIf { it.isNotBlank() }?.let(::File)
        if (env != null && hasJava(env)) return JdkChoice.Use(env, "JAVA_HOME")
        if (onPath(inherited - "JAVA_HOME")) return JdkChoice.Wrapper("java on PATH", dropJavaHome = env != null)
        val own = javaHome?.takeIf { it.isNotBlank() }?.let(::File)
        if (own != null && hasJava(own) && File(own, "bin/javac").isFile) return JdkChoice.Use(own, "the JDK DTA runs on")
        val tried = buildList {
            if (host != null) add(if (fromHost != null) "the IDE's Gradle JDK for this project ($fromHost) has no bin/java" else "the IDE has no Gradle JDK for this project")
            add(if (env != null) "JAVA_HOME ($env) has no bin/java" else "JAVA_HOME is not set")
            add("PATH has no java that runs")
            add(if (own != null) "the JDK DTA runs on ($own) has no javac" else "DTA's own runtime is unknown")
        }
        return JdkChoice.Missing(
            "No JDK to build with: ${tried.joinToString("; ")}.",
            "Set JAVA_HOME to a JDK (17 or newer) in the environment that starts DTA" +
                (if (host != null) ", or choose one in Android Studio: Settings > Build, Execution, Deployment > Build Tools > Gradle > Gradle JDK" else "") + ".",
        )
    }

    private fun hasJava(home: File) = File(home, "bin/java").let { it.isFile && it.canExecute() }

    companion object {
        /** Whether `java -version` runs from the PATH of [env] (its JAVA_HOME is not consulted by a plain `java`, but is dropped from the probe all the same). */
        fun javaOnPathRuns(env: Map<String, String>): Boolean {
            val dirs = (env["PATH"] ?: return false).split(File.pathSeparator).filter { it.isNotBlank() }
            val exe = dirs.map { File(it, "java") }.firstOrNull { it.isFile && it.canExecute() } ?: return false
            return runCatching {
                val process = ProcessBuilder(exe.path, "-version").redirectErrorStream(true)
                    .apply { environment().clear(); environment().putAll(env - "JAVA_HOME") }.start()
                process.outputStream.close()
                val drained = Thread { process.inputStream.readBytes() }.apply { isDaemon = true; start() }
                val finished = process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)
                if (!finished) process.destroyForcibly()
                drained.join(1_000)
                finished && process.exitValue() == 0
            }.getOrDefault(false)
        }
    }
}
