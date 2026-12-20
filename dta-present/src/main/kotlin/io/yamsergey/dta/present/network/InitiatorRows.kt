package io.yamsergey.dta.present.network

import io.yamsergey.dta.protocol.network.FrameClassifier

/** One line of the Initiator tab (079 C1). */
sealed interface InitiatorRow {
    /** An app frame: [name] (`PlacesViewModel.search { }`), [link] (`ViewModels.kt:44`, null without a file) and [full] frame text for the tooltip. */
    data class App(val name: String, val link: String?, val full: String, val first: Boolean, val frame: FrameLine) : InitiatorRow

    /** A library frame shown on its own (Show all, or a fold opened). */
    data class Library(val full: String, val generated: Boolean, val frame: FrameLine) : InitiatorRow

    /** A run of consecutive non-app frames: [count] of them, [library] their common package root (null for compiler glue alone); [run] numbers the runs of the stack, to open one. */
    data class Folded(val count: Int, val library: String?, val frames: List<FrameLine>, val run: Int = 0) : InitiatorRow {
        val text: String
            get() = if (library == null) "$count generated ${if (count == 1) "frame" else "frames"}"
            else "$count library ${if (count == 1) "frame" else "frames"}${library.takeIf { it.isNotEmpty() }?.let { " · $it" } ?: ""}"
    }

    /** The toggle at the end: "Show all N frames" / "Show fewer frames". */
    data class More(val total: Int, val showAll: Boolean) : InitiatorRow {
        val text: String get() = if (showAll) "Show fewer frames" else "Show all $total frames"
    }
}

/**
 * Feature 079 (C1): the initiator's stack as rows. App frames read by place (`Class.method`, lambdas as
 * `Class.method { }`, file facades without their `Kt`); consecutive non-app frames and the compiler's glue
 * around them fold into one line. Pure.
 */
object InitiatorRows {
    private val SAM = setOf("invoke", "invokeSuspend", "accept", "run", "call", "apply", "get")

    /**
     * [showAll]: every frame, none folded. [expanded]: the folded runs (by order of appearance) to show frame by frame.
     * A [InitiatorRow.More] ends the list when any run is folded.
     */
    fun of(view: InitiatorView, showAll: Boolean, expanded: Set<Int> = emptySet()): List<InitiatorRow> {
        val frames = view.frames
        val rows = ArrayList<InitiatorRow>()
        var hasRun = false
        var run = 0
        var i = 0
        while (i < frames.size) {
            val f = frames[i]
            if (f.app) { rows += app(f); i++; continue }
            var j = i
            while (j < frames.size && !frames[j].app) j++
            val group = frames.subList(i, j).toList()
            hasRun = true
            if (showAll || run in expanded) group.forEach { rows += library(it) } else rows += InitiatorRow.Folded(group.size, root(group), group, run)
            run++
            i = j
        }
        if (hasRun) rows += InitiatorRow.More(frames.size, showAll)
        return rows
    }

    private fun library(f: FrameLine) = InitiatorRow.Library(f.text, FrameClassifier.generated(f.className, f.method), f)

    private fun app(f: FrameLine) = InitiatorRow.App(
        name = nameOf(f),
        link = f.file?.let { file -> f.line?.let { "$file:$it" } ?: file },
        full = f.text, first = f.first, frame = f,
    )

    /** The most frequent two-segment package root among the run's real library frames; "…" after it when they differ; null when only glue. */
    private fun root(group: List<FrameLine>): String? {
        val real = group.filterNot { FrameClassifier.generated(it.className, it.method) }
        if (real.isEmpty()) return null
        val roots = real.map { it.className.substringBeforeLast('.', "").split('.').filter { s -> s.isNotEmpty() }.take(2).joinToString(".") }
        val counts = roots.groupingBy { it }.eachCount()
        val top = roots.distinct().maxByOrNull { counts.getValue(it) }!!
        return if (counts.size > 1) "$top, …" else top
    }

    /** `Class.method`, a lambda `Class.method { }`, a Kotlin file's function by its name. */
    fun nameOf(f: FrameLine): String {
        val simple = f.className.substringAfterLast('.')
        val (base, lambdaMethod) = method(f.method)
        if (simple.startsWith("$")) return "$simple.$base"
        val parts = simple.split('$')
        val outer = parts[0]
        val rest = parts.drop(1)
        fun isNumber(s: String) = s.isNotEmpty() && s.all { it.isDigit() }
        val anonymous = rest.isNotEmpty() && (isNumber(rest.last()) || rest.last().startsWith("lambda-"))
        if (outer == "ComposableSingletons") {
            val facade = rest.firstOrNull { !isNumber(it) && !it.startsWith("lambda-") }
            if (facade != null) return facade.removeSuffix("Kt") + " { }"
        }
        if (outer.length > 2 && outer.endsWith("Kt")) {
            val fn = rest.firstOrNull { !isNumber(it) && !it.startsWith("lambda-") } ?: base
            val lambda = rest.isNotEmpty() && anonymous || lambdaMethod
            return if (lambda && fn != "invoke") "$fn { }" else fn
        }
        // A nested class reads by its innermost named class (`Connection$StateManager` is `StateManager`).
        val cls = rest.takeWhile { it.isNotEmpty() && it[0].isUpperCase() && !isNumber(it) }.lastOrNull() ?: outer
        if (!anonymous) return "$cls.$base" + if (lambdaMethod) " { }" else ""
        val enclosing = rest.firstOrNull { it.isNotEmpty() && it[0].isLowerCase() && !it.startsWith("lambda-") }
        val sam = f.method in SAM
        return when {
            enclosing != null -> if (sam) "$cls.$enclosing { }" else "$cls.$enclosing.$base"
            else -> if (sam) "$cls { }" else "$cls.$base"
        }
    }

    /** The method as the person wrote it, and whether it is a compiled lambda body. */
    private fun method(raw: String): Pair<String, Boolean> {
        var m = raw
        if (m.startsWith("\$r8\$")) return m to false
        if (m.startsWith("access\$")) m = m.removePrefix("access\$")
        if (m.endsWith("\$default")) m = m.removeSuffix("\$default")
        var lambda = false
        if ("\$lambda" in m) { m = m.substringBefore("\$lambda"); lambda = true }
        if (!m.startsWith("-") && '-' in m) m = m.substringBefore('-')
        return m to lambda
    }
}
