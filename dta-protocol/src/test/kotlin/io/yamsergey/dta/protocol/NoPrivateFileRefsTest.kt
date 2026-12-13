package io.yamsergey.dta.protocol

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The public sources never name files of the private project repo (its specs, contracts, plans, QA
 * material). IDs (D-215, FR-004, "077 R13", "feature 071", T021) stay; paths and file names go.
 * Scans every tracked text file; this file is skipped because it holds the patterns.
 */
class NoPrivateFileRefsTest {
    private val docNames = listOf("plan", "spec", "research", "data-model", "quickstart", "tasks", "patterns", "constitution")
        .joinToString("|")

    private val forbidden = listOf(
        Regex("""\.\./(specs|\.specify|harness|fixtures)\b"""),
        Regex("""(^|[^\w/.-])qa/[a-z]"""),
        Regex("""\bspecs/\d{3}-"""),
        Regex("""\.specify/"""),
        Regex("""contracts/[\w-]*\.?[\w-]*\.md"""),
        Regex("""\b($docNames)\.md\b"""),
    )

    private val privateRoots = listOf("specs/", ".specify/", "qa/", ".claude/", "CLAUDE.md")

    private fun repoRoot(): File {
        var d: File? = File(System.getProperty("user.dir")).absoluteFile
        while (d != null && !File(d, "settings.gradle.kts").exists()) d = d.parentFile
        return d ?: fail("repo root not found")
    }

    private fun tracked(root: File): List<String> {
        val p = ProcessBuilder("git", "ls-files", "-z").directory(root).redirectErrorStream(true).start()
        val out = p.inputStream.readBytes().toString(Charsets.UTF_8)
        p.waitFor()
        return out.split('\u0000').filter { it.isNotEmpty() }
    }

    @Test
    fun noPrivateFilesAreTracked() {
        val bad = tracked(repoRoot()).filter { f -> privateRoots.any { f == it || f.startsWith(it) } }
        assertTrue(bad.isEmpty(), "private files tracked: $bad")
    }

    @Test
    fun noSourceNamesAPrivateFile() {
        val root = repoRoot()
        val self = "dta-protocol/src/test/kotlin/io/yamsergey/dta/protocol/NoPrivateFileRefsTest.kt"
        val hits = mutableListOf<String>()
        for (f in tracked(root)) {
            if (f == self) continue
            val file = File(root, f)
            if (!file.isFile) continue
            val bytes = file.readBytes()
            if (bytes.any { it == 0.toByte() }) continue
            file.readText().lineSequence().forEachIndexed { i, line ->
                if (forbidden.any { it.containsMatchIn(line) }) hits += "$f:${i + 1}: ${line.trim().take(120)}"
            }
        }
        assertTrue(hits.isEmpty(), "${hits.size} private file reference(s):\n" + hits.joinToString("\n"))
    }
}
