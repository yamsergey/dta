package io.yamsergey.dta.sidecar

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Found on the device: a helper named `run` inside a view's `apply { }` resolved to the standard library's `run`, so a
 * network call ran on the main thread and the sidecar stopped answering (ANR). Screens hand blocking work to the
 * session's worker through a helper that is not named `run` (or `let`, `also`), and never call the standard ones to do it.
 */
class MainThreadRulesTest {
    private val root = File(System.getProperty("dta.sidecar.res")).parentFile.resolve("kotlin")

    @Test
    fun `screens do not use the standard run to start work`() {
        val offenders = root.walkTopDown().filter { it.isFile && it.extension == "kt" && "/ui/" in it.path }
            .flatMap { f -> f.readLines().withIndex().filter { (_, line) -> Regex("""(^|[^.\w])run \{""").containsMatchIn(line) }.map { (i, line) -> "${f.name}:${i + 1}: ${line.trim()}" } }
            .toList()
        assertTrue(offenders.isEmpty(), "run { } in a screen: it may run on the main thread; use the session's worker helper:\n" + offenders.joinToString("\n"))
    }
}
