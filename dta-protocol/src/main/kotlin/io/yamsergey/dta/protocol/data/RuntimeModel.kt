package io.yamsergey.dta.protocol.data

import io.yamsergey.dta.protocol.rpc.DegradationMarker
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/** Feature 028: what the running process holds — activities, navigation, ViewModels, memory, threads, Hilt, functions. */

@Serializable
data class FragmentInfo(
    val className: String,
    val tag: String? = null,
    val id: Int = 0,
    val state: String,
    val visible: Boolean = false,
    val arguments: Map<String, String> = emptyMap(),
    val children: List<FragmentInfo> = emptyList(),
)

@Serializable
data class ActivityInfo(
    val id: String,
    val className: String,
    /** created, started, resumed, paused, stopped, destroyed. */
    val state: String,
    val task: Int,
    val focused: Boolean = false,
    val intent: String? = null,
    /** The intent's extras by key, each value as text (077: masked for agents, the keys stay). */
    val intentExtras: Map<String, String> = emptyMap(),
    val fragments: List<FragmentInfo> = emptyList(),
    val fragmentsNote: String? = null,
)

@Serializable
data class RuntimeActivities(val pid: Int, val process: String, val activities: List<ActivityInfo>)

@Serializable
data class NavEntryInfo(
    val id: String? = null,
    val route: String? = null,
    val destinationId: Int? = null,
    val label: String? = null,
    val arguments: Map<String, String> = emptyMap(),
    val lifecycle: String? = null,
    /** Navigation 3: the key, rendered. */
    val key: JsonElement? = null,
)

@Serializable
data class NavDestinationInfo(
    val route: String? = null,
    val id: Int = 0,
    val label: String? = null,
    /** composable, fragment, activity, dialog, navigation (a nested graph), … (the navigator's name). */
    val navigator: String,
    val arguments: List<String> = emptyList(),
    val deepLinks: List<String> = emptyList(),
    val start: Boolean = false,
    val children: List<NavDestinationInfo> = emptyList(),
)

@Serializable
data class NavHostInfo(
    val id: String,
    /** navigation (a NavController) or navigation3 (a NavDisplay back stack). */
    val kind: String,
    val backStack: List<NavEntryInfo>,
    val graph: NavDestinationInfo? = null,
)

@Serializable
data class NavigationState(val hosts: List<NavHostInfo>, val note: String? = null, val completeness: List<DegradationMarker> = emptyList())

/**
 * One property of a ViewModel, or one child of an opened part. Detailed form (the plugin, the command line's `--json`):
 * [value] is the whole value as JSON. Concise form (agents over MCP, 077 R8): no [value]; [short] is one line of at most
 * 120 characters, and [part] names what opens it (`<vmId>/<path>`) when there is more than [short] shows.
 */
@Serializable
data class PropertyInfo(
    /** The path to give runtime.vm.set (`state`, `state.coupon`). */
    val path: String,
    /** stateflow, livedata, state, field, savedstate, reference; item and field inside an opened part. */
    val kind: String,
    val type: String,
    val value: JsonElement? = null,
    val editable: Boolean,
    val note: String? = null,
    /** The property's name (the saved-state key, the list index, the field). */
    val name: String? = null,
    /** Concise form: the value in one line, never a cut of its JSON. */
    val short: String? = null,
    /** True when [short] shows values (so that masking for agents hides it); false for types, counts and null. */
    val hasValues: Boolean = false,
    /** What opens this value with `runtime.viewmodel part=<part>`; absent when [short] is all there is. */
    val part: String? = null,
    /** D-270: each list or map inside [value] that shows only its first page (200 items): where (`part`), how many are left (`count`), where to read on (`next`). */
    val omitted: List<io.yamsergey.dta.protocol.answers.OmittedItem>? = null,
    /** D-270: how to read what [omitted] names, with the parameters to give. */
    val how: String? = null,
    /** Detailed form: the paths inside [value] that runtime.vm.set takes one by one (`state.query`): simple fields reached through data classes. */
    val settable: List<String>? = null,
    /** D-378: the places inside [value] (names and indexes; empty: the whole of it) that hold no value of the app (a function, a reference by its class): never masked. */
    val nonValues: List<List<String>>? = null,
)

@Serializable
data class ViewModelInfo(
    val id: String,
    val className: String,
    val key: String? = null,
    val owner: String? = null,
    val properties: List<PropertyInfo> = emptyList(),
    val savedState: List<PropertyInfo>? = null,
)

@Serializable
data class ViewModelList(
    val viewModels: List<ViewModelInfo>,
    val completeness: List<DegradationMarker> = emptyList(),
    /** An empty listing says what was searched (the daemon adds it). */
    val note: String? = null,
)

/**
 * Feature 077 (R8): a ViewModel, or one of its properties or what is inside them, opened by [part]. Detailed form:
 * [value] to the depth asked (a list or map: the page asked for; a text: the window asked for), [children] each with
 * its own `part` where there is more. [total] says how many items or characters the whole has; [omitted] and [how]
 * say what this answer left out.
 */
@Serializable
data class ViewModelPart(
    val part: String,
    val name: String,
    val type: String,
    val kind: String,
    val short: String,
    val hasValues: Boolean = false,
    val value: JsonElement? = null,
    val children: List<PropertyInfo> = emptyList(),
    val offset: Int? = null,
    val total: Int? = null,
    /** The ViewModel itself (part = its id): class, key, owner. */
    val className: String? = null,
    val key: String? = null,
    val owner: String? = null,
    val editable: Boolean = false,
    val note: String? = null,
    val omitted: List<io.yamsergey.dta.protocol.answers.OmittedItem> = emptyList(),
    val how: String? = null,
    /** D-378: the places inside [value] (names and indexes; empty: the whole of it) that hold no value of the app (a function, a reference by its class): never masked. */
    val nonValues: List<List<String>>? = null,
)

@Serializable
data class MemoryState(
    val javaUsedBytes: Long,
    val javaMaxBytes: Long,
    val javaFreeBytes: Long,
    val nativeAllocatedBytes: Long,
    val nativeHeapBytes: Long,
    val pssKb: Int? = null,
    val gcCount: Long? = null,
    val gcTimeMs: Long? = null,
    val gcRun: Boolean = false,
)

@Serializable
data class ThreadInfo(
    val id: Long,
    val name: String,
    val state: String,
    val daemon: Boolean,
    val priority: Int,
    val group: String? = null,
    val stack: List<String> = emptyList(),
)

@Serializable
data class ThreadList(val threads: List<ThreadInfo>)

/**
 * Feature 035: one binding of a DI graph. [kind]: singleton (one instance, [created] once made),
 * factory (a new instance each time), scoped, instance (given to the graph), injected / assisted
 * (what an activity or ViewModel received).
 */
@Serializable
data class DiBinding(
    val type: String,
    val name: String,
    val runtimeType: String? = null,
    val created: Boolean = false,
    val kind: String? = null,
    val qualifier: String? = null,
    /** Feature 037: this binding's id in the report (`graph.binding`), what [dependsOn] names. */
    val id: String? = null,
    /** Feature 037: the bindings whose instances this one's instance holds (or, for injected / assisted, the binding that provided it). */
    val dependsOn: List<String> = emptyList(),
)

/**
 * D-104: what a DI report's links (used by / depends on) cannot show. They are read from created instances'
 * fields only, so a user that gets a binding at call time, holds a provider of it or is not created is not seen.
 * One text for the agents' answer (the graph's note) and the plugin's empty lists.
 */
object DiLinks {
    private const val LEAD = "Used by / depends on: only links seen in created instances' fields; "

    fun note(framework: String): String = LEAD + when (framework) {
        "koin" -> "factory definitions (ViewModels) have no instance to read, Koin's get() resolves at call time, and definitions not created yet are not seen."
        else -> "a factory or a Provider field resolves at call time, and bindings not created yet are not seen."
    }
}

/** A DI graph: [framework] hilt, dagger, metro or koin; [name] the component, graph or scope. */
@Serializable
data class DiGraph(val framework: String, val name: String, val bindings: List<DiBinding>, val note: String? = null)

@Serializable
data class DiReport(val graphs: List<DiGraph>, val note: String? = null)

@Serializable
data class AppFunctionInfo(
    val id: String,
    /** dta-state or appfunctions. */
    val source: String,
    val description: String = "",
    val invocable: Boolean,
    val note: String? = null,
)

@Serializable
data class FunctionList(val functions: List<AppFunctionInfo>, val note: String? = null)

@Serializable
data class InvokeResult(val id: String, val result: JsonElement? = null, val error: String? = null, val timelineEvent: String? = null)
