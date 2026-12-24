package io.yamsergey.dta.sidecar

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Constitution I: nothing of a third party ships into the host app with the sidecar. Read from the sidecar's resolved
 * runtime classpath: what it adds to the sidekick's is DTA's own modules and kotlinx-serialization (with the Kotlin
 * standard library and annotations every Kotlin module has). What the sidekick itself brings is the sidekick's concern.
 */
class NoThirdPartyDepsTest {
    private val lines = File(System.getProperty("dta.sidecar.graph")).readLines().filter { it.isNotBlank() }
    private val root = lines.first { it.startsWith("root ") }.removePrefix("root ")
    private val edges = lines.filter { " -> " in it }.map { it.substringBefore(" -> ") to it.substringAfter(" -> ") }
    private val children = edges.groupBy({ it.first }, { it.second })

    private fun allowed(component: String) =
        component.startsWith("project :dta-") ||
            component.startsWith("org.jetbrains.kotlinx:kotlinx-serialization") ||
            component.startsWith("org.jetbrains.kotlin:kotlin-stdlib") ||
            component == "org.jetbrains:annotations"

    /** Everything the sidecar reaches without going through the sidekick. */
    private fun reachedBesidesSidekick(): Set<String> {
        val seen = LinkedHashSet<String>()
        fun walk(c: String) {
            if (!seen.add(c) || c == "project :dta-sidekick") return
            children[c].orEmpty().forEach(::walk)
        }
        walk(root)
        return seen
    }

    @Test
    fun `the graph is the sidecar's`() {
        assertEquals("project :dta-sidecar", root)
        assertTrue("project :dta-sidekick" in children[root].orEmpty(), "the sidecar is built on the sidekick")
    }

    @Test
    fun `the sidecar adds DTA modules and kotlinx-serialization only`() {
        val offenders = reachedBesidesSidekick().filterNot { it == root || allowed(it) }
        assertTrue(offenders.isEmpty(), "third-party libraries the sidecar would ship into the app: $offenders")
    }

    @Test
    fun `the sidecar's own dependencies are the three DTA modules and the serialization library`() {
        val direct = children[root].orEmpty().filterNot { it.startsWith("org.jetbrains.kotlin:kotlin-stdlib") || it == "org.jetbrains:annotations" }.toSet()
        assertEquals(
            setOf("project :dta-sidekick", "project :dta-protocol", "project :dta-present-core", "org.jetbrains.kotlinx:kotlinx-serialization-json"),
            direct,
        )
    }
}
