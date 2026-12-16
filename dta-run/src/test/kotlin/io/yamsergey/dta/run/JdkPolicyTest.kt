package io.yamsergey.dta.run

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** D-304 (010 US5): the order in which a run chooses the JDK of `gradlew`. */
class JdkPolicyTest {
    private fun tmp(): File = Files.createTempDirectory("dta-jdk").toFile()

    /** A JDK folder; [javac] false is a JRE. */
    private fun jdk(javac: Boolean = true, java: Boolean = true): File = tmp().apply {
        File(this, "bin").mkdirs()
        if (java) File(this, "bin/java").apply { writeText("#!/bin/sh\n"); setExecutable(true) }
        if (javac) File(this, "bin/javac").apply { writeText("#!/bin/sh\n"); setExecutable(true) }
    }

    private val project = tmp()

    private fun policy(host: File? = null, javaHomeEnv: File? = null, path: Boolean = false, own: File? = null, hostThrows: Boolean = false) = JdkPolicy(
        host = JdkHost { if (hostThrows) error("no Gradle plugin") else host },
        inherited = listOfNotNull(javaHomeEnv?.let { "JAVA_HOME" to it.path }, "PATH" to "/usr/bin:/bin").toMap(),
        javaHome = own?.path,
        onPath = { path },
    )

    @Test
    fun `the host's Gradle JDK wins over an inherited JAVA_HOME and a java on PATH`() {
        val host = jdk(); val env = jdk()
        assertEquals(JdkChoice.Use(host, "host"), policy(host = host, javaHomeEnv = env, path = true, own = jdk()).choose(project).let { (it as JdkChoice.Use).copy(source = "host") })
        assertEquals(host, ((policy(host = host, javaHomeEnv = env, path = true).choose(project)) as JdkChoice.Use).home)
    }

    @Test
    fun `a host JDK that is not a JDK folder, or a host that fails, falls through to JAVA_HOME`() {
        val env = jdk()
        assertEquals(env, (policy(host = tmp(), javaHomeEnv = env).choose(project) as JdkChoice.Use).home)
        assertEquals(env, (policy(hostThrows = true, javaHomeEnv = env).choose(project) as JdkChoice.Use).home)
    }

    @Test
    fun `an inherited JAVA_HOME with bin java is used`() {
        val env = jdk(javac = false)
        assertEquals(env, (policy(javaHomeEnv = env, path = true).choose(project) as JdkChoice.Use).home)
    }

    @Test
    fun `an inherited JAVA_HOME without bin java is not used - a working java on PATH is left to gradlew, and the bad JAVA_HOME is taken off`() {
        val bad = jdk(java = false)
        val c = policy(javaHomeEnv = bad, path = true).choose(project)
        assertTrue(c is JdkChoice.Wrapper && c.dropJavaHome, "$c")
    }

    @Test
    fun `without JAVA_HOME a working java on PATH is left to gradlew`() {
        val c = policy(path = true, own = jdk()).choose(project)
        assertTrue(c is JdkChoice.Wrapper && !c.dropJavaHome, "$c")
    }

    @Test
    fun `without any other, the JDK DTA runs on is used when it has javac`() {
        val own = jdk()
        assertEquals(own, (policy(own = own).choose(project) as JdkChoice.Use).home)
    }

    @Test
    fun `a JRE of DTA's own with no javac is not a JDK - nothing found says what to set`() {
        val c = policy(own = jdk(javac = false)).choose(project)
        c as JdkChoice.Missing
        assertTrue("JAVA_HOME" in c.next && "Gradle JDK" in c.next, c.next)
        assertTrue("PATH" in c.reason && "JAVA_HOME" in c.reason, c.reason)
    }

    @Test
    fun `java on PATH counts only when it runs - a stub that fails does not`() {
        fun pathWith(script: String?): Map<String, String> {
            val dir = tmp()
            if (script != null) File(dir, "java").apply { writeText("#!/bin/sh\n$script\n"); setExecutable(true) }
            return mapOf("PATH" to "${dir.path}:/usr/bin-none", "JAVA_HOME" to "/nowhere")
        }
        assertTrue(JdkPolicy.javaOnPathRuns(pathWith("exit 0")))
        assertFalse(JdkPolicy.javaOnPathRuns(pathWith("echo 'Unable to locate a Java Runtime' 1>&2; exit 1")), "the macOS stub exists and runs, without a JDK")
        assertFalse(JdkPolicy.javaOnPathRuns(pathWith(null)), "no java on PATH")
    }
}
