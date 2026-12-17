package io.yamsergey.dta.studio.data

import io.yamsergey.dta.present.Units

/** The parts of the running app the Runtime tab lists (feature 028; DI is "Dependency injection", user decision 2026-11-29). */
enum class RuntimeSection(val label: String) {
    ACTIVITIES("Activities"), NAVIGATION("Navigation"), VIEWMODELS("ViewModels"), FUNCTIONS("Functions"), MEMORY("Memory"), THREADS("Threads"), DI("Dependency injection"),
}

/** What is known of each section's size; null while unread. */
data class RuntimeCounts(
    val activities: Int? = null,
    val hosts: Int? = null,
    val viewModels: Int? = null,
    val functions: Int? = null,
    val threads: Int? = null,
    val bindings: Int? = null,
)

/** The Runtime tab's actions in its left strip. */
enum class RuntimeAction { READ, COPY_ALL, COPY_STACK, NAVIGATE, BACK, INVOKE }

/** Feature 075: the words of the Runtime tab, with the right numbers (rule 6) and the time of the read (rule 5). */
object RuntimeCaptions {
    const val choose = "Select a section to see what the app holds."
    const val noViewModels = "No ViewModels alive in the app."
    const val noHosts = "No navigation host found in the app."
    const val noGraph = "No dependency graph found: DTA looked for Hilt, Dagger, Metro and Koin."

    /** A section's count at the right of its list row: "none", a number, or nothing while it has not been read. Memory has none: its snapshots are its own (074). */
    fun count(s: RuntimeSection, c: RuntimeCounts): String {
        val n = when (s) {
            RuntimeSection.ACTIVITIES -> c.activities
            RuntimeSection.NAVIGATION -> c.hosts
            RuntimeSection.VIEWMODELS -> c.viewModels
            RuntimeSection.FUNCTIONS -> c.functions
            RuntimeSection.THREADS -> c.threads
            RuntimeSection.DI -> c.bindings
            RuntimeSection.MEMORY -> null
        }
        return when (n) { null -> ""; 0 -> "none"; else -> "%,d".format(n) }
    }

    /** What the combo says when the list is narrow: the section and its count, or the section and the chosen item. */
    fun combo(s: RuntimeSection?, c: RuntimeCounts, item: String?): String = when {
        s == null -> "Choose a section"
        item != null -> "${s.label} › $item"
        else -> count(s, c).let { n -> if (n.isEmpty()) s.label else "${s.label} · $n" }
    }

    fun viewModels(n: Int, owners: Int, readAt: String) =
        "${Units.count(n, "ViewModel")}${if (owners > 0) " in ${Units.count(owners, "owner")}" else ""} · read $readAt"

    fun hosts(n: Int, readAt: String) = "${Units.count(n, "navigation host")} · read $readAt"

    fun functions(n: Int, invocable: Int, readAt: String) = "${Units.count(n, "function")}, $invocable can be invoked · read $readAt"

    /** The sidekick's reason for no functions, as a sentence of DTA's own. */
    fun noFunctions(note: String?): String = (note?.trim()?.takeIf { it.isNotEmpty() } ?: "the app registers no functions").let { it.replaceFirstChar(Char::uppercase) + if (it.endsWith(".")) "" else "." }

    private fun tip(s: RuntimeSection?, a: RuntimeAction): String? = when (a) {
        RuntimeAction.READ -> if (s == RuntimeSection.DI) "Look again" else "Read again"
        RuntimeAction.COPY_ALL -> if (s == RuntimeSection.THREADS) "Copy all stacks" else null
        RuntimeAction.COPY_STACK -> if (s == RuntimeSection.THREADS) "Copy the selected stack" else null
        RuntimeAction.NAVIGATE -> if (s == RuntimeSection.NAVIGATION) "Navigate…" else null
        RuntimeAction.BACK -> if (s == RuntimeSection.NAVIGATION) "Back" else null
        RuntimeAction.INVOKE -> if (s == RuntimeSection.FUNCTIONS) "Invoke…" else null
    }

    /** The tooltip of [a] for [s], or null when the section has no such action. */
    fun label(s: RuntimeSection?, a: RuntimeAction): String? = tip(s, a)

    /** The strip's actions for [s] (null: nothing chosen), in order, with their tooltips. */
    fun strip(s: RuntimeSection?): List<Pair<RuntimeAction, String>> = RuntimeAction.entries.mapNotNull { a -> label(s, a)?.let { a to it } }
}
