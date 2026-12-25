package io.yamsergey.dta.sidecar.ui

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Kotlin runs property initializers and init blocks in the order they are written. A property declared below an init block is still null
 * while that block runs: the Network screen set its list's adapter in init, the ListView asked the adapter for its count at once, and the
 * adapter read a snapshot declared further down, so the sidecar crashed on every open (1.0.2-081SF4, a phone). One written below init with
 * a value also overwrites whatever init stored in it. Every class of the sidecar declares its stored properties above its first init block.
 */
class FieldsBeforeInitTest {
    @Test
    fun `no class of the sidecar declares a stored property below its first init block`() {
        val root = File("src/main/kotlin")
        val found = mutableListOf<String>()
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            var afterInit = false
            file.readLines().forEachIndexed { i, line ->
                when {
                    TOP_LEVEL_CLASS.containsMatchIn(line) -> afterInit = false
                    line.startsWith("    init {") -> afterInit = true
                    afterInit && STORED.matches(line) && "get()" !in line && "by lazy" !in line ->
                        found += "${file.relativeTo(root)}:${i + 1}: ${line.trim()}"
                }
            }
        }
        assertEquals(emptyList(), found, "move these above the class's first init block")
    }

    private companion object {
        val TOP_LEVEL_CLASS = Regex("""^(?:(?:private|internal|abstract|open|data|sealed|inner)\s+)*(?:class|object)\s+\w+""")
        val STORED = Regex("""^    (?:(?:private|internal|protected|override|lateinit)\s+)*(?:val|var)\s+\w+.*=.*""")
    }
}
