package io.yamsergey.dta.sidecar.ui.vm

import io.yamsergey.dta.present.Clock
import io.yamsergey.dta.present.Units
import io.yamsergey.dta.present.data.PagedValue
import io.yamsergey.dta.present.network.DataNode
import io.yamsergey.dta.present.network.DataTrees
import io.yamsergey.dta.present.network.NodeKind
import io.yamsergey.dta.protocol.data.PropertyInfo
import io.yamsergey.dta.protocol.data.ViewModelInfo
import io.yamsergey.dta.sidecar.link.RuntimeApi
import io.yamsergey.dta.sidecar.ui.json.JsonViewModel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.TimeZone

private fun failure(what: String, e: Exception) = "Couldn't $what: ${e.message ?: e.javaClass.simpleName}"

/** The live ViewModels by the screen that owns them; the framework's (dependency injection, navigation, saved state) folded behind one line. */
class ViewModelListModel(private val api: RuntimeApi, private val appLabel: String) {
    class Item(val id: String, val name: String, val subtitle: String, val className: String)

    class Group(val title: String, val items: List<Item>)

    data class State(
        val groups: List<Group> = emptyList(),
        val framework: List<Item> = emptyList(),
        val frameworkGroups: List<Group> = emptyList(),
        val showFramework: Boolean = false,
        val needsApp: String? = null,
        val empty: String? = null,
        val notes: List<String> = emptyList(),
        val error: String? = null,
        val loaded: Boolean = false,
    ) {
        /** Said when everything alive is the framework's: the folded line alone reads like a list cut short. */
        val noneOfItsOwn: String?
            get() = "The app has no ViewModels of its own alive now.".takeIf { groups.isEmpty() && framework.isNotEmpty() }

        val frameworkLine: String?
            get() = framework.size.takeIf { it > 0 }?.let { n ->
                val count = Units.count(n, "framework ViewModel")
                // Only what these classes are: an app without Hilt is not told about it.
                val kinds = listOfNotNull("Hilt".takeIf { has("dagger.") || has("dagger/") }, "navigation".takeIf { has("androidx.navigation.") }, "saved state".takeIf { has("SavedStateHandle") })
                if (showFramework) "Hide $count" else "Show $count" + if (kinds.isEmpty()) "" else kinds.joinToString(", ", " (", ")")
            }

        private fun has(part: String) = framework.any { part in it.className }
    }

    @Volatile var state = State()
        private set

    var onChange: () -> Unit = {}

    @Synchronized
    fun load() {
        if (!api.running) {
            state = State(needsApp = "Open $appLabel to read its ViewModels.", loaded = true)
            onChange(); return
        }
        try {
            val list = api.viewModels()
            val (framework, mine) = list.viewModels.partition { isFramework(it.className) }
            fun byOwner(vms: List<ViewModelInfo>) = vms.groupBy { it.owner ?: "No owner known" }.map { (owner, of) -> Group(owner, of.map(::item)) }
            state = State(byOwner(mine), framework.map(::item), byOwner(framework), state.showFramework, empty = if (list.viewModels.isEmpty()) list.note ?: "No ViewModels alive." else null,
                notes = list.completeness.map { it.reason }, loaded = true)
        } catch (e: Exception) {
            state = state.copy(error = failure("read the ViewModels", e), loaded = true)
        }
        onChange()
    }

    @Synchronized
    fun toggleFramework() {
        state = state.copy(showFramework = !state.showFramework)
        onChange()
    }

    private fun item(vm: ViewModelInfo) = Item(vm.id, vm.className.substringAfterLast('.'), vm.properties.take(2).joinToString(" · ") { "${it.path} ${it.type}" }, vm.className)

    companion object {
        private val FRAMEWORK = listOf("androidx.", "dagger.", "com.google.android.", "dagger/")

        fun isFramework(className: String) = FRAMEWORK.any { className.startsWith(it) }
    }
}

/**
 * One ViewModel's state (feature 081, FR-051): read on open and on refresh only, with the read time, as a tree with each
 * object's one-line summary; a simple value of an editable state holder can be set through `runtime_vm_set`.
 */
class StateModel(
    private val api: RuntimeApi,
    private val id: String,
    private val appLabel: String,
    private val zone: TimeZone = TimeZone.getDefault(),
    private val now: () -> Long = System::currentTimeMillis,
    private val measure: (String) -> Int = { it.length * 7 },
    /** The JSON mode last chosen (shared with Network bodies); null: not remembered. */
    private val settings: io.yamsergey.dta.sidecar.settings.SidecarSettings? = null,
) {
    data class State(
        val title: String = "",
        val readAt: String? = null,
        val json: JsonViewModel? = null,
        val needsApp: String? = null,
        val error: String? = null,
        val loaded: Boolean = false,
    )

    private class Prop(val name: String, val editable: Boolean, val note: String?)

    @Volatile var state = State()
        private set

    var onChange: () -> Unit = {}

    private var props = emptyList<Prop>()

    /** A read as a screen built again takes it over (theme, size): the state is read on open and on Refresh only. */
    class Kept internal constructor(internal val state: State, internal val props: Any)

    fun keep(): Kept? = state.takeIf { it.json != null }?.let { Kept(it, props) }

    @Suppress("UNCHECKED_CAST")
    @Synchronized
    fun restore(kept: Kept) {
        props = kept.props as List<Prop>
        state = kept.state
        onChange()
    }

    @Synchronized
    fun load() {
        if (!api.running) {
            state = State(needsApp = "Open $appLabel to read its ViewModels.", loaded = true)
            onChange(); return
        }
        try {
            val part = api.viewModel(id)
            // No value is a null value (the answer's "value": null); saved state comes as a line and a part, not as a value.
            fun lineOnly(p: PropertyInfo) = p.value == null && p.part != null
            val tree = JsonObject(part.children.associate { (it.name ?: it.path) to (it.value ?: if (lineOnly(it)) JsonPrimitive(it.short ?: it.type) else JsonNull) })
            // As the plugin's Runtime: a reference reads as an arrow to its class, never as a quoted name.
            val labels = part.children.mapNotNull { p ->
                val text = if (p.kind == "reference") "→ " + p.type else if (lineOnly(p)) p.short ?: p.type else null
                text?.let { DataTrees.member("$", p.name ?: p.path) to it }
            }.toMap()
            // A list the sidekick cut to its first page: its real size is in the answer (as the plugin's Runtime reads it).
            val totals = part.children.flatMap { p -> PagedValue.of(p)?.totals().orEmpty().map { (segments, total) -> (listOf(p.name ?: p.path) + segments) to total } }
            props = part.children.map { Prop(it.name ?: it.path, it.editable, it.note) }
            state = State(part.name, "read " + Clock.time(now(), zone).take(8), JsonViewModel(tree.toString(), settings, measure, labels, summaries = true, totals = totals).also { it.expandAll() }, loaded = true)
        } catch (e: Exception) {
            state = state.copy(error = failure("read the state", e), loaded = true)
        }
        onChange()
    }

    private fun find(path: String): DataNode? {
        fun walk(n: DataNode): DataNode? = if (n.path == path) n else n.children.firstNotNullOfOrNull(::walk)
        return state.json?.root?.let(::walk)
    }

    /** Why [path] cannot be set, in words; null when it can. */
    @Synchronized
    fun whyNotEditable(path: String): String? {
        val node = find(path) ?: return "This value is not in the state."
        if (node.kind == NodeKind.OBJECT || node.kind == NodeKind.ARRAY) return "Only a simple value (text, number, true/false, null) can be set; this is an object or a list."
        if ('[' in path) return "A value inside a list cannot be set here; set the state holder's own fields."
        val top = path.removePrefix("$.").substringBefore('.')
        val prop = props.firstOrNull { it.name == top }
        if (prop != null && !prop.editable) return prop.note ?: "This property cannot be set."
        return null
    }

    /** Sets the simple value at [path] ([text] is what the person typed); returns what changed. The state is read again. */
    @Synchronized
    fun set(path: String, text: String): String {
        check(api.running) { "Open $appLabel to read its ViewModels." }
        whyNotEditable(path)?.let { throw IllegalStateException(it) }
        val node = find(path)!!
        // Whether the field is declared nullable is not in the answer: null goes to the app as the plugin and the CLI send it.
        val value: JsonElement = if (text == "null" && node.kind != NodeKind.STRING) JsonNull else when (node.kind) {
            // The word null sets no value, as it reads in the tree; in quotes it is the word.
            NodeKind.STRING -> when (text) { "null" -> JsonNull; "\"null\"" -> JsonPrimitive("null"); else -> JsonPrimitive(text) }
            NodeKind.NUMBER -> text.toLongOrNull()?.let(::JsonPrimitive) ?: text.toDoubleOrNull()?.let(::JsonPrimitive) ?: throw IllegalArgumentException("${node.key} takes a number; got \"$text\"")
            NodeKind.BOOLEAN -> when (text) { "true" -> JsonPrimitive(true); "false" -> JsonPrimitive(false); else -> throw IllegalArgumentException("${node.key} takes true or false; got \"$text\"") }
            else -> (runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonPrimitive) ?: throw IllegalArgumentException("${node.key} is null: give a JSON value (\"text\", 3, true, null); got \"$text\"")
        }
        val change = api.setProperty(id, path.removePrefix("$."), value).change
        load()
        return change
    }
}
