package io.yamsergey.dta.sidecar.ui.vm

import io.yamsergey.dta.present.Clock
import io.yamsergey.dta.present.Units
import io.yamsergey.dta.present.data.FunctionPlaces
import io.yamsergey.dta.present.data.PagedValue
import io.yamsergey.dta.present.network.DataNode
import io.yamsergey.dta.present.network.DataTrees
import io.yamsergey.dta.present.network.NodeKind
import io.yamsergey.dta.protocol.data.PropertyInfo
import io.yamsergey.dta.protocol.data.ViewModelInfo
import io.yamsergey.dta.protocol.data.ViewModelPart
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
            state = State(needsApp = needsApp(api, appLabel), loaded = true)
            onChange(); return
        }
        try {
            val list = api.viewModels()
            val (framework, mine) = list.viewModels.partition { isFramework(it.className) }
            // The app answers in the order it finds them in memory, which changes: owners by name (unknown last), then classes.
            fun byOwner(vms: List<ViewModelInfo>) = vms.sortedWith(compareBy({ it.owner == null }, { it.owner }, { it.className.substringAfterLast('.') }, { it.className }, { it.id }))
                .groupBy { it.owner ?: "No owner known" }.map { (owner, of) -> Group(owner, of.map(::item)) }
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
        /** The same value with more of it, or read again: the view keeps its place and what is open. */
        val continues: Boolean = false,
        /** Read again: what was not there before opens as on a first read. */
        val reread: Boolean = false,
    )

    private class Prop(val name: String, val editable: Boolean, val note: String?, val settable: List<String>)

    /** A cut list to read on: of which property, and where in it. */
    private data class MoreId(val property: String, val segments: List<String>)

    /** The answer as the tree is built from it, and the pages read of each cut property since. */
    private class Read(val part: ViewModelPart, val paged: Map<String, PagedValue>, val readAt: String)

    @Volatile var state = State()
        private set

    var onChange: () -> Unit = {}

    private var props = emptyList<Prop>()
    private var read: Read? = null

    /** A read as a screen built again takes it over (theme, size): the state is read on open and on Refresh only. */
    class Kept internal constructor(internal val state: State, internal val props: Any, internal val read: Any?)

    fun keep(): Kept? = state.takeIf { it.json != null }?.let { Kept(it, props, read) }

    @Suppress("UNCHECKED_CAST")
    @Synchronized
    fun restore(kept: Kept) {
        props = kept.props as List<Prop>
        read = kept.read as Read?
        state = kept.state
        onChange()
    }

    @Synchronized
    fun load() {
        if (!api.running) {
            state = State(needsApp = needsApp(api, appLabel), loaded = true)
            onChange(); return
        }
        try {
            val part = api.viewModel(id)
            props = part.children.map { Prop(it.name ?: it.path, it.editable, it.note, it.settable.orEmpty()) }
            // A list the sidekick cut to its first page: its real size and where to read on are in the answer (as the plugin's Runtime reads them).
            val paged = part.children.mapNotNull { p -> PagedValue.of(p)?.let { (p.name ?: p.path) to it } }.toMap()
            val now = Read(part, paged, "read " + Clock.time(now(), zone).take(8))
            read = now
            val again = state.json != null
            state = shown(now, continues = again).copy(reread = again)
        } catch (e: Exception) {
            state = state.copy(error = failure("read the state", e), loaded = true)
        }
        onChange()
    }

    private fun shown(read: Read, continues: Boolean = false): State {
        val part = read.part
        // No value is a null value (the answer's "value": null); saved state comes as a line and a part, not as a value.
        fun lineOnly(p: PropertyInfo) = p.value == null && p.part != null
        val tree = JsonObject(part.children.associate { p ->
            (p.name ?: p.path) to (read.paged[p.name ?: p.path]?.value ?: p.value ?: if (lineOnly(p)) JsonPrimitive(p.short ?: p.type) else JsonNull)
        })
        // As the plugin's Runtime: a reference reads as an arrow to its class, never as a quoted name.
        val labels = part.children.mapNotNull { p ->
            val text = if (p.kind == "reference") "→ " + p.type else if (lineOnly(p)) p.short ?: p.type else null
            text?.let { DataTrees.member("$", p.name ?: p.path) to it }
        }.toMap()
        val totals = read.paged.flatMap { (name, paged) -> paged.totals().map { (segments, total) -> (listOf(name) + segments) to total } }
        val mores = read.paged.flatMap { (name, paged) -> paged.cuts.map { more(name, it) } }
        val functions = part.children.flatMap { p ->
            val name = p.name ?: p.path
            (read.paged[name]?.functions ?: FunctionPlaces.of(p)).map { listOf(name) + it }
        }
        val json = JsonViewModel(tree.toString(), settings, measure, labels, summaries = true, totals = totals, mores = mores, functions = functions).also { it.expandAll() }
        return State(part.name, read.readAt, json, loaded = true, continues = continues)
    }

    private fun more(property: String, cut: PagedValue.Cut): JsonViewModel.More {
        // The words of the Graph's cut row, on every surface.
        val (text, action) = when {
            cut.loading -> cut.loadingText to null
            cut.error != null -> cut.errorText to cut.errorAction
            else -> "${cut.read} shown · ${cut.moreText}" to cut.actionText
        }
        return JsonViewModel.More(listOf(property) + cut.segments, text, action, MoreId(property, cut.segments), "${cut.label}: ${cut.read} of ${cut.total} read", name = cut.label)
    }

    /** Reads the next page of the cut list [id] names (a row's [JsonViewModel.More.id]); what is read stays. */
    fun readMore(id: Any) {
        id as MoreId
        val (from, paged, request) = synchronized(this) {
            val from = read ?: return
            val paged = from.paged[id.property] ?: return
            val at = paged.cuts.indexOfFirst { it.segments == id.segments }
            if (at < 0 || paged.cuts[at].loading) return
            val request = paged.begin(at)
            state = shown(from, continues = true)
            Triple(from, paged, request)
        }
        onChange()
        // Read outside the lock: the screen asks the model what can be edited meanwhile.
        val answer = runCatching { api.page(request.part, request.offset, request.limit) }
        synchronized(this) {
            // Read again meanwhile: the page belongs to the read before.
            if (read !== from) return
            val at = paged.cuts.indexOfFirst { it.segments == id.segments }
            if (at >= 0) answer.fold({ paged.applied(at, it) }, { paged.failed(at, it.message ?: it.javaClass.simpleName) })
            state = shown(from, continues = true)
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
        val inside = path.removePrefix("$.")
        val prop = props.firstOrNull { it.name == inside.substringBefore('.') } ?: return null
        // A field inside is set when the app says so, also where the property as a whole cannot be.
        if ('.' in inside) {
            if (inside in prop.settable) return null
            return (if (prop.editable) null else prop.note) ?: "This field cannot be set: only simple fields of data classes in a changeable property can."
        }
        return if (prop.editable) null else prop.note ?: "This property cannot be set."
    }

    /** Sets the simple value at [path] ([text] is what the person typed); returns what changed. The state is read again. */
    @Synchronized
    fun set(path: String, text: String): String {
        check(api.running) { needsApp(api, appLabel) }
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

/** Why nothing is read from an app that cannot answer now. */
private fun needsApp(api: io.yamsergey.dta.sidecar.link.RuntimeApi, appLabel: String): String =
    if (api.silent) "$appLabel did not answer (it may be stalled): its ViewModels are read when it answers again."
    else "Open $appLabel to read its ViewModels."
