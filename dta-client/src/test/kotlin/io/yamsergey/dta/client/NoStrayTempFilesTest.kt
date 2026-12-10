package io.yamsergey.dta.client

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * D-179: everything DTA writes on the developer's computer that can hold app traffic or app data lives under
 * the DTA home (`DtaHome.scratch`: `<home>/tmp/<use>`), so deleting the home deletes it all. This scans the
 * production sources of every module and fails on the ways a file ends up elsewhere: the system temp folder
 * (`java.io.tmpdir`, `createTempFile` / `createTempDirectory` without a folder under the home, `deleteOnExit`).
 * A path the user or an agent chose (`--output`, a HAR target, the Save dialog) is not a temp file and is not affected.
 */
class NoStrayTempFilesTest {
    private val rules = listOf(
        Rule("java.io.tmpdir", Regex("""java\.io\.tmpdir""")),
        Rule("TMPDIR/TEMP from the environment", Regex("""getenv\(\s*"(TMPDIR|TEMP|TMP)"""")),
        Rule("createTempFile / createTempDirectory / createTempDir", Regex("""createTemp(File|Directory|Dir)\b""")),
        Rule("deleteOnExit", Regex("""deleteOnExit""")),
        Rule("a fixed /tmp path", Regex(""""/(private/)?tmp(/|")""")),
    )

    private data class Rule(val name: String, val pattern: Regex)

    /** Source file suffix -> the lines that may match, with why. */
    private val allowed: Map<String, Pair<Regex, String>> = mapOf(
        "dta-client/src/main/kotlin/io/yamsergey/dta/client/DtaScratch.kt" to (Regex("createTemp") to "the helper itself: it makes the files under the home"),
        "dta-daemon/src/main/kotlin/io/yamsergey/dta/daemon/store/BodyStore.kt" to (Regex("""createTempFile\("body-", "\.part", root\)""") to "a half-written body inside the store's own folder, under the home"),
    )

    @Test
    fun `no production source writes a temp file outside the DTA home`() {
        val root = repoRoot()
        val found = mutableListOf<String>()
        root.listFiles { f -> f.isDirectory && File(f, "src/main").isDirectory }!!.sortedBy { it.name }.forEach { module ->
            File(module, "src/main").walkTopDown().filter { it.isFile && it.extension in setOf("kt", "java") }.forEach { file ->
                val rel = file.relativeTo(root).invariantSeparatorsPath
                found += violations(rel, file.readText())
            }
        }
        assertTrue(found.isEmpty(), message(found))
    }

    @Test
    fun `the scan sees what it must forbid`() {
        fun bad(text: String, path: String = "dta-x/src/main/kotlin/A.kt") = violations(path, text).size
        assertEquals(1, bad("""val d = File(System.getProperty("java.io.tmpdir"))"""))
        assertEquals(1, bad("""val f = File.createTempFile("dta-body-", ".bin")"""))
        assertEquals(1, bad("""val f = File.createTempFile("dta-body-", ".bin", dir)"""), "a folder is not enough: it must come from DtaScratch")
        assertEquals(1, bad("""val d = Files.createTempDirectory("x")"""))
        assertEquals(1, bad("""val d = kotlin.io.path.createTempFile()"""))
        assertEquals(1, bad("""f.deleteOnExit()"""))
        assertEquals(1, bad("""val d = File("/tmp/dta")"""))
        assertEquals(0, bad("""val f = scratch.file("mcp-bodies", "dta-body-")"""))
        assertEquals(0, bad("""// never java.io.tmpdir: createTempFile""") + bad(" * java.io.tmpdir") + bad("/** createTempFile */"))
        assertEquals(0, bad("""val f = File.createTempFile("body-", ".part", root)""", "dta-daemon/src/main/kotlin/io/yamsergey/dta/daemon/store/BodyStore.kt"))
        assertEquals(1, bad("""val f = File.createTempFile("other-", ".part", root)""", "dta-daemon/src/main/kotlin/io/yamsergey/dta/daemon/store/BodyStore.kt"))
    }

    private fun violations(path: String, text: String): List<String> {
        val allow = allowed[path]
        return text.lines().withIndex().mapNotNull { (i, line) ->
            val code = line.trim()
            if (code.startsWith("//") || code.startsWith("*") || code.startsWith("/*")) return@mapNotNull null
            if (allow != null && allow.first.containsMatchIn(line)) return@mapNotNull null
            rules.firstOrNull { it.pattern.containsMatchIn(line) }?.let { "$path:${i + 1}: ${it.name}: $code" }
        }
    }

    private fun message(found: List<String>) = buildString {
        appendLine("Files DTA writes must live under the DTA home, not in the system temp folder (D-179):")
        appendLine("they can hold an app's traffic or data, and deleting the home must delete all of them.")
        appendLine("Use DtaHome.resolve().scratch (DtaScratch): scratch.file(\"<use>\", prefix, suffix) or scratch.directory(\"<use>\", prefix),")
        appendLine("which give owner-only files under <home>/tmp/<use> that the daemon sweeps after 24 h; delete them yourself when done.")
        appendLine("A path the user or agent chose (--output, HAR target, Save dialog) is fine and needs none of this.")
        appendLine("If a use really is inside the home already, add it to the allowlist in this test with the reason.")
        appendLine("Found:")
        found.forEach { appendLine("  $it") }
    }

    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").isFile) dir = dir.parentFile
        return dir ?: error("settings.gradle.kts not found above ${System.getProperty("user.dir")}")
    }
}
