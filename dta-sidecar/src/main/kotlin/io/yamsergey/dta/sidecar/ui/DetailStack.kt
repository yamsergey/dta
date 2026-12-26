package io.yamsergey.dta.sidecar.ui

/**
 * What a section has open (feature 081, FR-072): [open] starts from a row of the list, [push] goes a level deeper, [back]
 * goes up. From 600 dp ([twoPane]) it sits beside the list, whose row stays [selected]; on a phone it covers the section.
 */
class DetailStack<T>(val twoPane: Boolean) {
    private val levels = ArrayList<T>()

    /** The key of the list's row that was opened; null with nothing open. */
    var selected: String? = null
        private set

    val current: T? get() = levels.lastOrNull()
    val depth: Int get() = levels.size

    /** Whether the section's own top bar steps aside: only on a phone. */
    val coversSection: Boolean get() = !twoPane && levels.isNotEmpty()

    fun open(key: String, level: T) {
        levels.clear()
        levels += level
        selected = key
    }

    fun push(level: T) {
        levels += level
    }

    /** False when nothing was open. */
    fun back(): Boolean {
        if (levels.isEmpty()) return false
        levels.removeAt(levels.size - 1)
        if (levels.isEmpty()) selected = null
        return true
    }
}
