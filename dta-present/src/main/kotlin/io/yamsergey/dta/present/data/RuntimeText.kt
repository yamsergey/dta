package io.yamsergey.dta.present.data

import io.yamsergey.dta.present.Units
import io.yamsergey.dta.present.network.DataTrees
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import io.yamsergey.dta.protocol.data.FunctionList
import io.yamsergey.dta.protocol.data.DiReport
import io.yamsergey.dta.protocol.data.MemoryState
import io.yamsergey.dta.protocol.data.NavDestinationInfo
import io.yamsergey.dta.protocol.data.NavigationState
import io.yamsergey.dta.protocol.data.RuntimeActivities
import io.yamsergey.dta.protocol.data.ThreadList
import io.yamsergey.dta.protocol.data.PropertyInfo
import io.yamsergey.dta.protocol.data.ViewModelList
import io.yamsergey.dta.protocol.data.ViewModelPart
import kotlinx.serialization.json.JsonPrimitive

/** Feature 028: the running process as text (CLI), from the results agents get as JSON. */
object RuntimeText {
    fun activities(a: RuntimeActivities): String = buildString {
        append("pid ${a.pid} ${a.process}")
        if (a.activities.isEmpty()) append("\n  no activities")
        a.activities.forEach { x ->
            append("\n  ${x.className.substringAfterLast('.')}  ${x.state}  task ${x.task}")
            if (x.focused) append("  focused")
            append("  (${x.id})")
            x.intent?.takeIf { it.isNotBlank() }?.let { append("\n    intent $it") }
            x.fragments.forEach { f -> append("\n    fragment ${f.className.substringAfterLast('.')}${f.tag?.let { " #$it" } ?: ""}  ${f.state}") }
            x.fragmentsNote?.let { append("\n    $it") }
        }
    }

    fun navigation(n: NavigationState): String = buildString {
        n.note?.let { append(it) }
        n.hosts.forEachIndexed { i, h ->
            if (i > 0 || n.note != null) append("\n\n")
            append("${h.kind} ${h.id}\n  back stack (top last)")
            h.backStack.forEach { e ->
                append("\n    ").append(e.route ?: e.label ?: e.destinationId?.toString() ?: "?")
                if (e.arguments.isNotEmpty()) append("  ").append(e.arguments.entries.joinToString(" ") { "${it.key}=${it.value}" })
            }
            h.graph?.let { g -> append("\n  graph"); g.children.forEach { destination(it, 2) } }
        }
        n.completeness.forEach { append("\nDegraded: ${it.reason}") }
    }

    private fun StringBuilder.destination(d: NavDestinationInfo, depth: Int) {
        append("\n").append("  ".repeat(depth)).append(d.route ?: d.label ?: d.id.toString()).append("  ").append(d.navigator)
        if (d.arguments.isNotEmpty()) append("  args: ${d.arguments.joinToString()}")
        if (d.deepLinks.isNotEmpty()) append("  links: ${d.deepLinks.joinToString()}")
        if (d.start) append("  (start)")
        d.children.forEach { destination(it, depth + 1) }
    }

    fun viewModels(l: ViewModelList, forPlugin: Boolean = false, pagedOf: (vmId: String, property: Int) -> PagedValue? = { _, _ -> null }): String = buildString {
        if (l.viewModels.isEmpty()) append(l.note ?: "No ViewModels alive.")
        l.viewModels.forEachIndexed { i, vm ->
            if (i > 0) append("\n\n")
            append("${vm.className.substringAfterLast('.')}  ${vm.id}")
            vm.owner?.let { append("  ($it)") }
            val name = vm.className.substringAfterLast('.')
            vm.properties.forEachIndexed { index, p ->
                // What the tab has read of it, not the first answer's page (D-303).
                val paged = if (forPlugin) pagedOf(vm.id, index) ?: PagedValue.of(p) else null
                append("\n  ${if (p.editable) "✎" else " "} ${p.path}  ${p.kind}  ${if (forPlugin) shortened(p, paged, name) else shown(p)}")
                // D-270: a list shown with its first page only says how many it has left and how to read on.
                // The plugin says counts in its words; how to read on is for agents (D-300).
                if (forPlugin) {
                    paged?.summaryLines()?.forEach { append("\n    $it") }
                    p.note?.substringAfter("shown cut (", "")?.substringBefore("):")?.takeIf { it.isNotEmpty() }?.let { append("\n    ${p.path}: $it") }
                } else p.omitted?.forEach { o -> append("\n    ${o.count} more items of ${o.list}: ${p.how}") }
            }
            vm.savedState?.let { saved ->
                append("\n  saved state")
                saved.forEach { p -> append("\n  ✎ ${p.path}  ${if (forPlugin) shortened(p, null, name) else shown(p)}") }
            }
        }
        l.completeness.forEach { append("\nDegraded: ${it.reason}") }
    }

    /**
     * The plugin's section summary holds many ViewModels: a value's JSON up to [SUMMARY_VALUE] characters; a longer one as its
     * fields and counts in that room, saying how long it is and where the whole of it reads.
     */
    private fun shortened(p: PropertyInfo, paged: PagedValue?, vm: String): String {
        val value = paged?.value ?: p.value ?: return shown(p)
        val functions = paged?.functions ?: FunctionPlaces.of(p)
        val json = plain(value, functions)
        if (json.length <= SUMMARY_VALUE) return json
        val fields = paged?.totals().orEmpty().mapNotNull { (segments, total) -> segments.singleOrNull()?.let { it to total } }.toMap()
        return ValueSummary.of(value, SUMMARY_VALUE, { it.length }, paged?.rootSize, fields, functions) +
            "\n    shortened from ${json.length} characters: open ${p.path} of $vm to see it"
    }

    private const val SUMMARY_VALUE = 2000

    /** The JSON as printed: a function (at a place of [functions]) is no string, so it stands without quotes. */
    private fun plain(value: JsonElement, functions: List<List<String>>): String {
        if (functions.isEmpty()) return value.toString()
        fun write(v: JsonElement, at: List<String>): String = when {
            v is JsonObject -> v.entries.joinToString(",", "{", "}") { (k, x) -> "${JsonPrimitive(k)}:${write(x, at + k)}" }
            v is JsonArray -> v.withIndex().joinToString(",", "[", "]") { (i, x) -> write(x, at + "$i") }
            v is JsonPrimitive && v.isString && v.content == DataTrees.FUNCTION && at in functions -> v.content
            else -> v.toString()
        }
        return write(value, emptyList())
    }

    /** A property's value: the whole JSON (detailed), or its one line and the part that opens it (concise, 077). */
    private fun shown(p: PropertyInfo): String = when {
        p.value != null -> plain(p.value!!, FunctionPlaces.of(p))
        else -> (p.short ?: "") + (p.part?.let { "  [part $it]" } ?: "")
    }

    /** Feature 077: an opened ViewModel part: its line, its children each with the part that opens it, what is left. */
    fun viewModelPart(p: ViewModelPart): String = buildString {
        append(p.part).append("  ").append(p.short)
        val offset = p.offset
        if (p.total != null && offset != null) {
            val text = p.children.isEmpty() && p.value is JsonPrimitive
            // A text's window is counted on the app's text, as its total is: what is printed may be a mask of another length.
            val shownCount = if (text) p.total!! - offset - p.omitted.sumOf { it.count ?: 0 } else p.children.size
            val unit = if (text) "characters" else "items"
            append("  $unit $offset..${offset + shownCount - 1} of ${p.total}")
        }
        p.className?.let { append("\n  class $it") }
        p.key?.let { append("\n  key $it") }
        p.owner?.let { append("\n  owner $it") }
        if (p.children.isEmpty() && p.value != null) append("\n").append(plain(p.value!!, p.nonValues.orEmpty()))
        p.children.forEach { c ->
            append("\n  ${if (c.editable) "✎ " else ""}${c.name ?: c.path}  ${c.short ?: c.value?.let { plain(it, FunctionPlaces.of(c)) } ?: ""}")
            c.part?.let { append("  [part $it]") }
        }
        p.note?.let { append("\n").append(it) }
        p.omitted.sumOf { it.count ?: 0 }.takeIf { it > 0 }?.let { n -> append("\n$n more ${if (p.children.isEmpty()) "characters" else "items"}; ${p.how}") }
    }

    fun memory(m: MemoryState): String = "Java heap ${Units.bytes(m.javaUsedBytes)} of ${Units.bytes(m.javaMaxBytes)} · native ${Units.bytes(m.nativeAllocatedBytes)}" +
        (m.pssKb?.let { " · PSS ${Units.bytes(it * 1024L)}" } ?: "") +
        (m.gcCount?.let { " · $it collections" + (m.gcTimeMs?.let { t -> " ($t ms)" } ?: "") } ?: "") +
        (if (m.gcRun) " · after a GC DTA ran" else "")

    fun threads(t: ThreadList): String = t.threads.joinToString("\n") { th ->
        "${th.name}  ${th.state}${if (th.daemon) "  daemon" else ""}  prio ${th.priority}" + th.stack.take(12).joinToString("") { "\n    at $it" } +
            (if (th.stack.size > 12) "\n    … ${th.stack.size - 12} more" else "")
    }

    /** Feature 035: every DI graph, its bindings with kind and instance. */
    fun di(r: DiReport): String = buildString {
        // Feature 037: what each binding depends on, by name.
        val names = DiBrowser(r).nodes.associate { it.id to it.binding.name }
        r.graphs.forEachIndexed { i, g ->
            if (i > 0) append("\n")
            append("${g.framework}  ${g.name}")
            g.note?.let { append("\n  ").append(it) }
            g.bindings.forEach { b ->
                append("\n  ${b.type}  ${b.name}")
                b.kind?.let { append("  ").append(it) }
                b.qualifier?.let { append("  @").append(it) }
                append(
                    when {
                        b.kind == "assisted" -> "  → ${b.runtimeType ?: "?"}  (assisted: passed by the caller)"
                        b.runtimeType != null -> "  → ${b.runtimeType}"
                        b.kind == "factory" -> "  (a new one each time)"
                        else -> "  (not created yet)"
                    },
                )
                if (b.dependsOn.isNotEmpty()) append("  ← needs ").append(b.dependsOn.joinToString(", ") { names[it] ?: it })
            }
        }
        r.note?.let { if (r.graphs.isNotEmpty()) append("\n"); append(it) }
    }

    fun functions(f: FunctionList): String = buildString {
        f.functions.forEach { x -> append("${x.id}  ${x.source}${if (x.invocable) "" else "  (listed only)"}${x.description.takeIf { it.isNotEmpty() }?.let { "  — $it" } ?: ""}\n") }
        f.note?.let { append(it) }
    }.trimEnd()
}
