package io.yamsergey.dta.sidekick.runtime

import io.yamsergey.dta.sidekick.util.ConstructorParams
import io.yamsergey.dta.sidekick.util.ProcessNames
import io.yamsergey.dta.sidekick.util.TypeNames
import android.app.Activity
import android.content.Context
import io.yamsergey.dta.protocol.data.ActivityInfo
import io.yamsergey.dta.protocol.data.AppFunctionInfo
import io.yamsergey.dta.protocol.data.FragmentInfo
import io.yamsergey.dta.protocol.data.FunctionList
import io.yamsergey.dta.protocol.data.DiBinding
import io.yamsergey.dta.protocol.data.DiGraph
import io.yamsergey.dta.protocol.data.DiReport
import io.yamsergey.dta.protocol.data.MemoryState
import io.yamsergey.dta.protocol.data.NavDestinationInfo
import io.yamsergey.dta.protocol.data.NavEntryInfo
import io.yamsergey.dta.protocol.data.NavHostInfo
import io.yamsergey.dta.protocol.data.NavigationState
import io.yamsergey.dta.protocol.data.PropertyInfo
import io.yamsergey.dta.protocol.data.RuntimeActivities
import io.yamsergey.dta.protocol.data.ThreadInfo
import io.yamsergey.dta.protocol.data.ThreadList
import io.yamsergey.dta.protocol.data.ViewModelInfo
import io.yamsergey.dta.protocol.data.ViewModelList
import io.yamsergey.dta.protocol.data.ViewModelPart
import kotlinx.serialization.json.JsonObject
import io.yamsergey.dta.protocol.rpc.DegradationMarker
import io.yamsergey.dta.protocol.rpc.InvalidParamsException
import io.yamsergey.dta.sidekick.data.LiveObjects
import io.yamsergey.dta.sidekick.data.Reflect
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import java.lang.reflect.Field
import java.lang.reflect.Modifier

/**
 * Feature 028: what the running process holds. Read on request, written only by explicit calls;
 * the app's objects are found as live objects (agent) or from ActivityThread.
 */
internal class Runtime(private val context: Context) {
    private val loader get() = context.classLoader

    private fun id(o: Any) = Integer.toHexString(System.identityHashCode(o))

    // ---- activities ----

    fun activities(): RuntimeActivities = Main.call {
        RuntimeActivities(android.os.Process.myPid(), ProcessNames.current() ?: "(unknown)", activityRecords().map { (a, paused, stopped) ->
            val state = lifecycleState(a)
                ?: when { a.isDestroyed -> "destroyed"; stopped -> "stopped"; paused -> "paused"; else -> "resumed" }
            val (fragments, note) = fragments(a)
            ActivityInfo(id(a), a.javaClass.name, state, a.taskId, a.hasWindowFocus(), a.intent?.let { describe(it) }, a.intent?.let { extras(it) }.orEmpty(), fragments, note)
        })
    }

    /** An androidx LifecycleOwner's state by reflection (the sidekick does not link androidx.lifecycle). */
    private fun lifecycleState(owner: Any): String? = runCatching {
        (Reflect.call(Reflect.call(owner, "getLifecycle")!!, "getCurrentState") as Enum<*>).name.lowercase()
    }.getOrNull()

    /** Feature 077: the intent's extras, each value as text; one that cannot be read (a custom Parcelable) is named so. */
    private fun extras(i: android.content.Intent): Map<String, String> = runCatching {
        val b = i.extras ?: return emptyMap()
        b.keySet().associateWith { k -> runCatching { @Suppress("DEPRECATION") b.get(k).toString().take(200) }.getOrDefault("(unreadable)") }
    }.getOrDefault(emptyMap())

    private fun describe(i: android.content.Intent) = listOfNotNull(i.action, i.data?.toString(), i.component?.shortClassName).joinToString(" ")

    @Suppress("UNCHECKED_CAST")
    fun activityRecords(): List<Triple<Activity, Boolean, Boolean>> {
        val at = Class.forName("android.app.ActivityThread")
        val current = at.getMethod("currentActivityThread").invoke(null)
        val map = at.getDeclaredField("mActivities").apply { isAccessible = true }.get(current) as Map<Any, Any>
        return map.values.mapNotNull { r ->
            val a = runCatching { r.javaClass.getDeclaredField("activity").apply { isAccessible = true }.get(r) as Activity? }.getOrNull() ?: return@mapNotNull null
            val paused = runCatching { r.javaClass.getDeclaredField("paused").apply { isAccessible = true }.getBoolean(r) }.getOrDefault(false)
            val stopped = runCatching { r.javaClass.getDeclaredField("stopped").apply { isAccessible = true }.getBoolean(r) }.getOrDefault(false)
            Triple(a, paused, stopped)
        }
    }

    private fun fragments(a: Activity): Pair<List<FragmentInfo>, String?> {
        if (!Values.isA(a.javaClass, "androidx.fragment.app.FragmentActivity")) return emptyList<FragmentInfo>() to null
        return runCatching { manager(Reflect.call(a, "getSupportFragmentManager")!!) to null }
            .getOrElse { emptyList<FragmentInfo>() to "fragments not read: ${it.javaClass.simpleName} ${it.message ?: ""}" }
    }

    private fun manager(fm: Any): List<FragmentInfo> = (Reflect.call(fm, "getFragments") as List<*>).filterNotNull().map { f ->
        val args = (Reflect.call(f, "getArguments") as? android.os.Bundle)?.let { b -> b.keySet().associateWith { k -> @Suppress("DEPRECATION") b.get(k).toString().take(200) } }.orEmpty()
        FragmentInfo(
            f.javaClass.name, Reflect.call(f, "getTag") as String?, Reflect.call(f, "getId") as Int,
            lifecycleState(f) ?: "unknown",
            Reflect.call(f, "isVisible") as Boolean, args,
            runCatching { manager(Reflect.call(f, "getChildFragmentManager")!!) }.getOrDefault(emptyList()),
        )
    }

    // ---- navigation ----

    private fun controllers(): List<Any>? = LiveObjects.of("androidx.navigation.NavController", loader)

    fun navigation(): NavigationState {
        val controllers = controllers()
        val hosts = mutableListOf<NavHostInfo>()
        val failures = mutableListOf<DegradationMarker>()
        controllers?.forEach { c ->
            runCatching { hosts += Main.call { controller(c) } }
                .onFailure { failures += DegradationMarker(NAME, "a NavController (${c.javaClass.simpleName}) was not read: ${it.javaClass.simpleName} ${it.message ?: ""}".trim()) }
        }
        // The app's own stack (keys) over the NavEntry list a NavDisplay overload derives from it.
        val stacks = Nav3Stacks.all().let { all -> all.filterNot { s -> s.any { it?.javaClass?.name == "androidx.navigation3.runtime.NavEntry" } && all.size > 1 } }
        stacks.forEach { stack ->
            hosts += NavHostInfo(id(stack), "navigation3", stack.toList().map { key -> NavEntryInfo(route = keyName(key), key = Values.render(contentKey(key), maxDepth = 3)) })
        }
        val completeness = failures + if (controllers == null) listOf(DegradationMarker(NAME, "NavControllers cannot be found (${LiveObjects.reason}); only Navigation 3 stacks seen by the timeline are listed")) else emptyList()
        val note = if (hosts.isEmpty()) "no navigation host: the app has no NavController alive and no Navigation 3 NavDisplay was shown" else null
        return NavigationState(hosts, note, completeness)
    }

    /** A Navigation 3 stack item: the app's key (a NavEntry gives its key). */
    private fun contentKey(k: Any?): Any? = if (k != null && k.javaClass.name == "androidx.navigation3.runtime.NavEntry") runCatching { Reflect.call(k, "getKey") }.getOrNull() ?: k else k

    private fun keyName(k: Any?): String {
        val key = contentKey(k) ?: return "null"
        if (key is CharSequence || key is Number || key is Enum<*>) return key.toString().take(120)
        val simple = key.javaClass.simpleName.ifEmpty { key.javaClass.name }
        return if (Values.instanceFields(key.javaClass).isEmpty()) simple else runCatching { key.toString() }.getOrDefault(simple).take(120)
    }

    private fun controller(c: Any): NavHostInfo {
        val stack = (runCatching { Reflect.call(Reflect.call(c, "getCurrentBackStack")!!, "getValue") as List<*> }.getOrNull()
            ?: runCatching { (Reflect.call(c, "getBackQueue") as Iterable<*>).toList() }.getOrDefault(emptyList()))
        val entries = stack.filterNotNull().map { e ->
            val d = Reflect.call(e, "getDestination")
            NavEntryInfo(
                Reflect.call(e, "getId") as String?, d?.let { route(it) }, d?.let { Reflect.call(it, "getId") as Int },
                // The graph itself is the stack's first entry; with type-safe routes it has no route or label (it read "0").
                d?.let { Reflect.call(it, "getLabel")?.toString() ?: "(navigation graph)".takeIf { _ -> route(d) == null && Values.isA(d.javaClass, "androidx.navigation.NavGraph") } },
                (Reflect.call(e, "getArguments") as? android.os.Bundle)?.let { b -> b.keySet().filterNot { it.startsWith("android-support-nav") }.associateWith { k -> @Suppress("DEPRECATION") b.get(k).toString() } }.orEmpty(),
                lifecycleState(e),
            )
        }
        val graph = runCatching { Reflect.call(c, "getGraph") }.getOrNull()?.let { destination(it, null) }
        return NavHostInfo(id(c), "navigation", entries, graph)
    }

    private fun route(d: Any) = runCatching { Reflect.call(d, "getRoute") as String? }.getOrNull()

    private fun destination(d: Any, startOfParent: Any?): NavDestinationInfo {
        val isGraph = Values.isA(d.javaClass, "androidx.navigation.NavGraph")
        val children = if (isGraph) (d as Iterable<*>).filterNotNull().let { list ->
            val start = runCatching { Reflect.call(d, "getStartDestinationId") }.getOrNull()
            list.map { destination(it, start) }
        } else emptyList()
        @Suppress("UNCHECKED_CAST")
        val declared = runCatching { (Reflect.call(d, "getArguments") as Map<String, *>).keys.toList() }.getOrDefault(emptyList())
        // Route placeholders are arguments too, declared or not ("product/{id}").
        val args = (declared + Regex("\\{([^\\}?]+)\\??\\}").findAll(route(d) ?: "").map { it.groupValues[1] }).distinct()
        // Navigation 2.9 keeps a destination's deep links in its `impl`; older versions on the destination.
        val links = listOf(d, runCatching { Reflect.field(d, "impl") }.getOrNull()).filterNotNull().firstNotNullOfOrNull { o ->
            (Reflect.field(o, "deepLinks") as? List<*>)?.mapNotNull { l -> l?.let { runCatching { Reflect.call(it, "getUriPattern") as String? }.getOrNull() } }
        }.orEmpty()
        val idValue = Reflect.call(d, "getId") as Int
        return NavDestinationInfo(
            route(d), idValue, Reflect.call(d, "getLabel")?.toString(), Reflect.call(d, "getNavigatorName") as String,
            args, links, startOfParent == idValue, children,
        )
    }

    private fun host(hostId: String?): Any {
        val hosts = (controllers() ?: throw IllegalStateException("NavControllers cannot be found: ${LiveObjects.reason}")).toMutableList<Any>().apply { addAll(Nav3Stacks.all()) }
        return when {
            hostId != null -> hosts.firstOrNull { id(it) == hostId } ?: throw InvalidParamsException("no navigation host $hostId (runtime navigation lists them)")
            hosts.size == 1 -> hosts.single()
            hosts.isEmpty() -> throw InvalidParamsException("the app has no navigation host alive")
            else -> throw InvalidParamsException("the app has ${hosts.size} navigation hosts: give host (${hosts.joinToString { id(it) }})")
        }
    }

    fun navigate(route: String?, uri: String?, hostId: String?): String {
        val c = host(hostId)
        if (c is List<*>) throw InvalidParamsException("a Navigation 3 back stack holds the app's own keys: DTA can go back on it, not create a key")
        Main.call {
            if (uri != null) Reflect.invoke(c.javaClass.methods.first { it.name == "navigate" && it.parameterTypes.contentEquals(arrayOf(android.net.Uri::class.java)) }, c, android.net.Uri.parse(uri))
            else Reflect.invoke(c.javaClass.methods.first { it.name == "navigate" && it.parameterTypes.contentEquals(arrayOf(String::class.java)) }, c, route ?: throw InvalidParamsException("give a route or uri"))
        }
        return "navigated to ${uri ?: route}"
    }

    fun back(hostId: String?): String {
        val c = host(hostId)
        if (c is MutableList<*>) {
            return Main.call {
                if (c.size <= 1) throw InvalidParamsException("the Navigation 3 back stack has one key left: nothing to go back to")
                val removed = try { c.removeAt(c.lastIndex) } catch (_: UnsupportedOperationException) {
                    throw InvalidParamsException("this Navigation 3 back stack is a read-only list: the app owns it")
                }
                "removed ${keyName(removed)}"
            }
        }
        val popped = Main.call { Reflect.call(c, "popBackStack") as Boolean }
        return if (popped) "went back" else "nothing to go back to (the controller is at its start)"
    }

    // ---- ViewModels ----

    private fun viewModelObjects(): List<Any>? = LiveObjects.of("androidx.lifecycle.ViewModel", loader)

    fun viewModels(filter: String?, concise: Boolean = false): ViewModelList {
        val vms = viewModelObjects() ?: return ViewModelList(emptyList(), listOf(DegradationMarker(NAME, "ViewModels cannot be found: ${LiveObjects.reason}")))
        val (keys, owners) = owners()
        return ViewModelList(vms.filter { filter == null || it.javaClass.name.contains(filter, ignoreCase = true) }.map { vm ->
            val (props, saved) = properties(vm, if (concise) id(vm) else null, id(vm))
            ViewModelInfo(id(vm), vm.javaClass.name, keys[vm], owners[vm], props, saved)
        })
    }

    /**
     * Feature 077 (R8): a ViewModel, or one of its properties or what is inside, opened by [part] (`<vmId>/<name>/…`), detailed.
     * The saved state is the part `<vmId>/savedState` unless a property is named so.
     */
    fun viewModel(part: String, depth: Int, offset: Int, limit: Int?, detailed: Boolean = false): ViewModelPart {
        val names = ValueParts.split(part)
        val vmId = names.first()
        val vm = viewModel(vmId)
        if (names.size == 1) {
            // D-290: a ViewModel opened as detailed gives each property's value, with what is cut named (omitted, how); concise gives a line and a part.
            val (props, saved) = properties(vm, if (detailed) null else vmId, vmId)
            val (keys, owners) = owners()
            val children = props + listOfNotNull(saved?.let {
                PropertyInfo("savedState", "savedstate", "SavedStateHandle", null, false, name = "savedState", short = "SavedStateHandle (${it.size})", part = "$vmId/savedState")
            })
            return ViewModelPart(
                vmId, vm.javaClass.simpleName, vm.javaClass.simpleName, "viewmodel", "${vm.javaClass.simpleName} (${children.size} properties)",
                children = children, className = vm.javaClass.name, key = keys[vm], owner = owners[vm],
            )
        }
        val first = names[1]
        val all = props(vm)
        val prop = all.firstOrNull { it.name == first }
        val rest = names.drop(2)
        if (prop == null) {
            val handle = handleOf(vm)
            if (first == "savedState" && handle != null) {
                val keys = (Reflect.call(handle, "keys") as Set<*>).map { it.toString() }
                if (rest.isEmpty()) {
                    val children = keys.map { k -> ValueParts.concise(vmId, k, "savedstate", Reflect.call(handle, "get", k), listOf("savedState", k), editable = true).copy(path = k) }
                    return ViewModelPart(
                        "$vmId/savedState", "savedState", "SavedStateHandle", "savedstate", "SavedStateHandle (${keys.size})", children = children, total = keys.size,
                        value = JsonObject(keys.associateWith { k -> JsonPrimitive(ValueParts.short(Reflect.call(handle, "get", k)).text) }),
                    )
                }
                val key = rest.first()
                if (key !in keys) throw InvalidParamsException("no saved-state key '$key' in ${vm.javaClass.simpleName} (it has ${keys.joinToString()})")
                val value = ValueParts.resolve(Reflect.call(handle, "get", key), rest.drop(1))
                return ValueParts.open(value, part, rest.last(), depth, offset, window(value, limit), kind = "savedstate", editable = rest.size == 1, detailed = detailed)
            }
            throw InvalidParamsException("${vm.javaClass.simpleName} has no property '$first' (it has ${all.joinToString { it.name }}${if (handle != null) ", savedState" else ""}); open $vmId for its properties")
        }
        val v = prop.value
        val holder = v?.let { Values.holder(it) }
        if (holder == null && Values.isReference(v)) throw InvalidParamsException("${prop.name} is a reference to an object the ViewModel uses (${v!!.javaClass.name}): DTA shows it by its class; runtime.heap.instances reads such an object")
        val kind = holder?.first ?: "field"
        val value = ValueParts.resolve(v, rest)
        val writable = (if (holder != null) Values.isA(v.javaClass, MUTABLE[kind]!!) else !Modifier.isFinal(prop.field.modifiers)) &&
            Values.takesNewValue(if (holder != null) holder.second else v)
        val settable = settable(if (holder != null) holder.second else v, prop.name, writable).orEmpty().toSet()
        val at = names.drop(1).joinToString(".")
        return ValueParts.open(value, part, rest.lastOrNull() ?: prop.name, depth, offset, window(value, limit), kind = if (rest.isEmpty()) kind else "field",
            editable = rest.isEmpty() && writable, settable = settable, at = at, detailed = detailed)
    }

    /** A text opens in windows of characters, anything else in pages of items. */
    private fun window(value: Any?, limit: Int?): Int = limit ?: if (ValueParts.unwrap(value) is CharSequence) ValueParts.TEXT_WINDOW else ValueParts.PAGE

    /** Each ViewModel's key in its store and who owns the store (activity / back-stack entry / fragment). */
    private fun owners(): Pair<Map<Any, String>, Map<Any, String>> {
        val keys = java.util.IdentityHashMap<Any, String>()
        val owners = java.util.IdentityHashMap<Any, String>()
        val storeOwner = java.util.IdentityHashMap<Any, String>()
        runCatching { activityRecords().forEach { (a, _, _) -> runCatching { storeOwner[Reflect.call(a, "getViewModelStore")!!] = "activity ${a.javaClass.simpleName}" } } }
        LiveObjects.of("androidx.navigation.NavBackStackEntry", loader).orEmpty().forEach { e ->
            runCatching {
                val store = Reflect.call(e, "getViewModelStore")!!
                storeOwner[store] = "back stack entry ${Reflect.call(e, "getDestination")?.let { route(it) } ?: ""}".trim()
            }
        }
        // Navigation 3 entries (rememberViewModelStoreNavEntryDecorator): ViewModelStoreProvider entries, key → store.
        LiveObjects.of("androidx.lifecycle.viewmodel.ViewModelStoreProvider\$Entry", loader).orEmpty().forEach { e ->
            runCatching {
                val store = Reflect.field(e, "store") ?: return@runCatching
                // Navigation 2 keeps its back-stack entries' stores here too (keyed by entry id): those stay owned by the entry.
                if (store !in storeOwner) storeOwner[store] = "navigation 3 entry ${keyName(Reflect.field(e, "key"))}"
            }
        }
        LiveObjects.of("androidx.lifecycle.ViewModelStore", loader).orEmpty().forEach { store ->
            val map = Reflect.fields(store.javaClass).firstOrNull { Map::class.java.isAssignableFrom(it.type) }?.get(store) as? Map<*, *> ?: return@forEach
            map.forEach { (k, vm) -> if (vm != null) { keys[vm] = k.toString(); storeOwner[store]?.let { owners[vm] = it } } }
        }
        return keys to owners
    }

    private val SAVED_STATE_HANDLE = SavedStateLookup.HANDLE

    /** The store's other ViewModels (where a SavedStateHandlesVM sits) with [vm]'s key. */
    private fun storeOf(vm: Any): Pair<String?, Collection<Any?>> {
        LiveObjects.of("androidx.lifecycle.ViewModelStore", loader).orEmpty().forEach { store ->
            val map = Reflect.fields(store.javaClass).firstOrNull { Map::class.java.isAssignableFrom(it.type) }?.get(store) as? Map<*, *> ?: return@forEach
            map.entries.firstOrNull { it.value === vm }?.let { return it.key.toString() to map.values }
        }
        return null to emptyList()
    }

    private fun handleOf(vm: Any): Any? {
        val field = props(vm).firstNotNullOfOrNull { p -> p.value?.takeIf { Values.isA(it.javaClass, SAVED_STATE_HANDLE) } }
        if (field != null) return field
        val (key, siblings) = storeOf(vm)
        return SavedStateLookup.find(vm, null, key, siblings)
    }

    private class Prop(val name: String, val field: Field, val value: Any?)

    /** The ViewModel's own properties, deduplicated (the public `uiState` over its `_uiState`). */
    private fun props(vm: Any): List<Prop> {
        val fields = generateSequence(vm.javaClass as Class<*>) { it.superclass }
            .takeWhile { !it.name.startsWith("androidx.lifecycle.") && it != Any::class.java }
            .flatMap { it.declaredFields.asSequence() }
            .filter { !Modifier.isStatic(it.modifiers) && !it.isSynthetic }
            .onEach { runCatching { it.isAccessible = true } }.toList()
        val seen = java.util.IdentityHashMap<Any, Prop>()
        val out = mutableListOf<Prop>()
        for (f in fields) {
            val name = f.name.removeSuffix("\$delegate").let { if (it.contains('$')) return@let null else it } ?: continue
            // Feature 033: a public asStateFlow() view is the same state as its private mutable flow.
            val value = Values.unwrapReadonly(runCatching { f.get(vm) }.getOrNull())
            val prop = Prop(name, f, value)
            val existing = value?.takeIf { it !is Number && it !is String && it !is Boolean }?.let { seen[it] }
            if (existing != null) {
                if (existing.name.startsWith("_") && !name.startsWith("_")) { out[out.indexOf(existing)] = prop; seen[value] = prop }
                continue
            }
            value?.let { seen[it] = prop }
            out += prop
        }
        return out
    }

    /** [conciseFor] is the ViewModel's id for the concise form (a line and a part per property, no value), null for the detailed one. */
    private fun properties(vm: Any, conciseFor: String? = null, vmId: String = id(vm)): Pair<List<PropertyInfo>, List<PropertyInfo>?> {
        var saved: List<PropertyInfo>? = null
        val list = props(vm).mapNotNull { p ->
            val v = p.value
            if (v != null && Values.isA(v.javaClass, SAVED_STATE_HANDLE)) { saved = savedState(v, conciseFor); return@mapNotNull null }
            val holder = v?.let { Values.holder(it) }
            if (holder != null) {
                val (kind, inner) = holder
                val mutable = Values.isA(v.javaClass, MUTABLE[kind]!!)
                val whole = mutable && Values.takesNewValue(inner)
                // A value shown cut cannot be set whole (it would write the cut copy back): fields inside it by path still can.
                val rendered = Values.renderCut(inner)
                val json = rendered.json
                val cut = rendered.cut
                val (omitted, how) = ValueParts.cutStatement(vmId, listOf(p.name), rendered.lists)
                val note = when {
                    !mutable -> "read-only $kind"
                    cut -> ValueParts.cutNote(p.name, rendered)
                    else -> null
                }
                if (conciseFor != null) ValueParts.concise(conciseFor, p.name, kind, inner, editable = whole && !cut, note = note).copy(type = inner?.javaClass?.simpleName ?: "null")
                else PropertyInfo(p.name, kind, inner?.javaClass?.simpleName ?: "null", json, whole && !cut, note, name = p.name, omitted = omitted.takeIf { it.isNotEmpty() }, how = how,
                    settable = settable(inner, p.name, mutable), nonValues = rendered.nonValues.takeIf { it.isNotEmpty() })
            } else if (Values.isReference(v)) {
                val function = Values.isFunction(v)
                PropertyInfo(
                    p.name, "reference", if (function) "function" else v!!.javaClass.simpleName.ifEmpty { v.javaClass.name },
                    kotlinx.serialization.json.JsonPrimitive(if (function) Values.FUNCTION else v!!.javaClass.name).takeIf { conciseFor == null }, false,
                    if (function) "a function: there is no value to show" else "a reference to an object the ViewModel uses (a repository, client, context): shown by its class, not serialized", name = p.name,
                    short = (if (function) Values.FUNCTION else v!!.javaClass.name).takeIf { conciseFor != null },
                )
            } else {
                val simple = v == null || v is Number || v is String || v is Boolean || v is Enum<*> || (Values.copyMethod(v.javaClass) != null)
                val rendered = Values.renderCut(v)
                val json = rendered.json
                val (omitted, how) = ValueParts.cutStatement(vmId, listOf(p.name), rendered.lists)
                val editable = !Modifier.isFinal(p.field.modifiers) && simple && !rendered.cut
                if (conciseFor != null) ValueParts.concise(conciseFor, p.name, "field", v, editable = editable, note = ValueParts.cutNote(p.name, rendered)).copy(type = p.field.type.simpleName)
                else PropertyInfo(p.name, "field", p.field.type.simpleName, json, editable, ValueParts.cutNote(p.name, rendered), name = p.name, omitted = omitted.takeIf { it.isNotEmpty() }, how = how,
                    settable = settable(v, p.name, !Modifier.isFinal(p.field.modifiers)), nonValues = rendered.nonValues.takeIf { it.isNotEmpty() })
            }
        }
        if (saved == null) handleOf(vm)?.let { saved = savedState(it, conciseFor) }
        return list to saved
    }

    /** What inside [value] can be set by path when its property takes a new value ([writable]). */
    private fun settable(value: Any?, name: String, writable: Boolean): List<String>? =
        if (!writable) null else runCatching { Values.settableFields(value, name) }.getOrNull()?.takeIf { it.isNotEmpty() }

    private fun savedState(handle: Any, conciseFor: String? = null): List<PropertyInfo> = runCatching {
        (Reflect.call(handle, "keys") as Set<*>).map { k ->
            val v = Reflect.call(handle, "get", k)
            if (conciseFor != null) ValueParts.concise(conciseFor, k.toString(), "savedstate", v, path = listOf("savedState", k.toString()), editable = true).copy(path = k.toString())
            else PropertyInfo(k.toString(), "savedstate", v?.javaClass?.simpleName ?: "null", Values.render(v), true, name = k.toString())
        }
    }.getOrDefault(emptyList())

    private fun viewModel(vmId: String): Any = (viewModelObjects() ?: throw IllegalStateException("ViewModels cannot be found: ${LiveObjects.reason}"))
        .firstOrNull { id(it) == vmId } ?: throw InvalidParamsException("ViewModel $vmId is gone: it was cleared, or the app restarted since the id was given (ids last while the ViewModel lives); list the ViewModels again with runtime.viewmodels")

    fun setProperty(vmId: String, path: String, value: JsonElement): String {
        val vm = viewModel(vmId)
        val segments = path.split('.')
        val prop = props(vm).firstOrNull { it.name == segments[0] } ?: throw InvalidParamsException("${vm.javaClass.simpleName} has no property ${segments[0]} (it has ${props(vm).joinToString { it.name }})")
        val v = prop.value
        val holder = v?.let { Values.holder(it) }
        fun next(current: Any?, declared: Class<*>): Any? = try {
            if (segments.size == 1) Values.convert(value, current, declared) else Values.with(current ?: throw IllegalArgumentException("${segments[0]} is null: set it whole"), segments.drop(1), value)
        } catch (e: IllegalArgumentException) {
            throw InvalidParamsException("${path}: ${e.message}")
        }
        if (holder != null) {
            val (kind, inner) = holder
            if (!Values.isA(v.javaClass, MUTABLE[kind]!!)) throw InvalidParamsException("${segments[0]} is a read-only $kind: DTA changes only Mutable ones")
            val updated = next(inner, inner?.javaClass ?: String::class.java)
            when (kind) {
                "stateflow" -> Reflect.invoke(v.javaClass.methods.first { it.name == "setValue" && it.parameterTypes.size == 1 }, v, updated)
                else -> Main.call { Reflect.invoke(v.javaClass.methods.first { it.name == "setValue" && it.parameterTypes.size == 1 }, v, updated) }
            }
        } else {
            if (Modifier.isFinal(prop.field.modifiers)) throw InvalidParamsException("${segments[0]} is a val: DTA does not change final fields")
            val updated = next(v, prop.field.type)
            Main.call { prop.field.set(vm, updated) }
        }
        return "${vm.javaClass.simpleName}.$path = $value"
    }

    fun setSaved(vmId: String, key: String, value: JsonElement): String {
        val vm = viewModel(vmId)
        val handle = handleOf(vm)
            ?: throw InvalidParamsException("${vm.javaClass.simpleName} keeps no SavedStateHandle in a field")
        val current = Reflect.call(handle, "get", key)
        val converted = try {
            if (current != null) Values.convert(value, current, current.javaClass) else natural(value)
        } catch (e: IllegalArgumentException) { throw InvalidParamsException("$key: ${e.message}") }
        Main.call { Reflect.call(handle, "set", key, converted) }
        return "${vm.javaClass.simpleName} saved state $key = $value"
    }

    private fun natural(v: JsonElement): Any? = when {
        v is JsonNull -> null
        v is JsonPrimitive && v.isString -> v.content
        v is JsonPrimitive && v.content == "true" || v is JsonPrimitive && v.content == "false" -> v.content.toBoolean()
        v is JsonPrimitive -> v.content.toLongOrNull()?.let { if (it in Int.MIN_VALUE..Int.MAX_VALUE) it.toInt() else it } ?: v.content.toDouble()
        else -> throw InvalidParamsException("a new saved-state key takes a string, number, boolean or null")
    }

    // ---- memory, threads ----

    fun memory(gc: Boolean): MemoryState {
        if (gc) { java.lang.Runtime.getRuntime().gc(); System.runFinalization() }
        val r = java.lang.Runtime.getRuntime()
        val mi = android.os.Debug.MemoryInfo().also { android.os.Debug.getMemoryInfo(it) }
        return MemoryState(
            r.totalMemory() - r.freeMemory(), r.maxMemory(), r.freeMemory(),
            android.os.Debug.getNativeHeapAllocatedSize(), android.os.Debug.getNativeHeapSize(), mi.totalPss,
            android.os.Debug.getRuntimeStat("art.gc.gc-count")?.toLongOrNull(), android.os.Debug.getRuntimeStat("art.gc.gc-time")?.toLongOrNull(), gc,
        )
    }

    fun threads(stacks: Boolean, filter: String?): ThreadList = ThreadList(
        Thread.getAllStackTraces().entries.filter { filter == null || it.key.name.contains(filter, ignoreCase = true) }.sortedBy { it.key.name }.map { (t, st) ->
            ThreadInfo(t.id, t.name, t.state.name.lowercase(), t.isDaemon, t.priority, t.threadGroup?.name, if (stacks) st.map { it.toString() } else emptyList())
        },
    )

    // ---- DI (feature 035) ----

    /** Every DI graph in the app: Hilt components and what Hilt injected, Metro graphs, Dagger components, Koin. */
    fun di(filter: String?): DiReport {
        val graphs = mutableListOf<DiGraph>()
        // Feature 037: each binding's live instance, to link who depends on whom.
        instances = java.util.IdentityHashMap()
        val notes = mutableListOf<String>()
        graphs += hiltGraphs()
        val found = runCatching { graphClasses() }.onFailure { notes += "Metro graphs and Dagger components cannot be looked for: the app's classes cannot be listed (${it.message})" }.getOrDefault(emptyList())
        for ((framework, cls) in found) {
            val live = LiveObjects.of(cls)
            if (live == null) { notes += "$framework ${cls.name}: its live instance cannot be found (${LiveObjects.reason})"; continue }
            live.forEach { g ->
                val name = (cls.interfaces.firstOrNull { DiReaders.isMetroGraph(cls) }?.simpleName ?: cls.simpleName) + " " + id(g)
                graphs += DiReaders.providerGraph(framework, name, g, skip = { f -> f.type.name.endsWith("Impl") || f.type == cls }, instances = instances)
            }
        }
        if (graphs.any { it.framework == "metro" }) graphs += viewModelInjections("metro") { vm ->
            vm.javaClass.annotations.any { it.annotationClass.java.name.let { n -> n == "dev.zacsweers.metro.Inject" || n == "dev.zacsweers.metro.AssistedInject" } } ||
                vm.javaClass.declaredConstructors.any { c -> c.annotations.any { it.annotationClass.java.name.startsWith("dev.zacsweers.metro.") } }
        }
                runCatching { DiReaders.koin(loader, instances) }.onFailure { notes += "Koin is in the app but its definitions cannot be read: ${it.message}" }.getOrNull()?.let { graphs += it }
        lastDiGraphs = graphs.toList()
        val linked = DiReaders.link(graphs, instances)
        val shown = linked.map { g ->
            if (filter == null || g.name.contains(filter, true) || g.framework.equals(filter, true)) g
            else g.copy(bindings = g.bindings.filter { it.type.contains(filter, true) || (it.runtimeType?.contains(filter, true) ?: false) || it.name.contains(filter, true) })
        }.filter { filter == null || it.bindings.isNotEmpty() || it.name.contains(filter, true) || it.framework.equals(filter, true) }
        val note = (notes + listOfNotNull("no dependency injection graph found: looked for Hilt, Dagger, Metro and Koin".takeIf { graphs.isEmpty() && notes.isEmpty() })).joinToString("; ").ifEmpty { null }
        return DiReport(shown, note)
    }

    private var instances = java.util.IdentityHashMap<DiBinding, Any>()
    private var lastDiGraphs: List<DiGraph> = emptyList()

    /** Feature 074: the link of each heap instance to a DTA view (activity, viewmodel, navcontroller, di-binding) and its state where known. */
    fun heapLinks(objects: List<Any?>): List<Pair<io.yamsergey.dta.protocol.data.HeapLink?, String?>> {
        fun names(o: Any) = generateSequence<Class<*>>(o.javaClass) { it.superclass }.map { it.name }.toSet()
        var providers: java.util.IdentityHashMap<Any, String>? = null
        val states: Map<String, String> by lazy { runCatching { activities().activities.associate { it.id to it.state } }.getOrDefault(emptyMap()) }
        return objects.map { o ->
            when {
                o == null -> null to null
                o is Activity -> io.yamsergey.dta.protocol.data.HeapLink("activity", id(o)) to when {
                    o.isDestroyed -> "destroyed"
                    o.isFinishing -> "finishing"
                    else -> states[id(o)]
                }
                "androidx.lifecycle.ViewModel" in names(o) -> io.yamsergey.dta.protocol.data.HeapLink("viewmodel", id(o)) to null
                "androidx.navigation.NavController" in names(o) -> io.yamsergey.dta.protocol.data.HeapLink("navcontroller", id(o)) to null
                o.javaClass.name.startsWith("java.") || o.javaClass.name.startsWith("android.") || o.javaClass.name.startsWith("kotlin.") || o is Class<*> -> null to null
                else -> {
                    if (providers == null) providers = runCatching { di(null); DiReaders.providers(lastDiGraphs, instances) }.getOrDefault(java.util.IdentityHashMap())
                    providers!![o]?.let { io.yamsergey.dta.protocol.data.HeapLink("di-binding", it) } to null
                }
            }
        }
    }

    /** Hilt components (singleton, live activities' ones) and what Hilt injected into live objects. */
    private fun hiltGraphs(): List<DiGraph> {
        val app = context.applicationContext
        fun componentOf(holder: Any): Any? = runCatching {
            val manager = Reflect.call(holder, "componentManager") ?: return@runCatching null
            Reflect.call(manager, "generatedComponent")
        }.getOrNull()
        val components = mutableListOf<Pair<String, Any>>()
        componentOf(app)?.let { components += "singleton" to it }
        runCatching { activityRecords().forEach { (a, _, _) -> componentOf(a)?.let { components += "activity ${a.javaClass.simpleName}" to it } } }
        if (components.isEmpty()) return emptyList()
        // Links to parent components (…CImpl fields) are not bindings.
        // An activity component usually has no bindings of its own (its injections are listed after).
        return components.map { (scope, c) -> DiReaders.providerGraph("hilt", "$scope (${c.javaClass.simpleName})", c, skip = { f -> f.type.name.contains("CImpl") }, instances = instances) }
            .filter { it.bindings.isNotEmpty() || it.name.startsWith("singleton") } + injections()
    }

    /**
     * What Hilt injected into the live objects it serves — an activity's `@Inject` fields, a
     * `@HiltViewModel`'s constructor parameters (assisted ones marked) — with the instance each got.
     */
    private fun injections(): List<DiGraph> {
        val out = mutableListOf<DiGraph>()
        runCatching {
            activityRecords().forEach { (a, _, _) ->
                if (runCatching { Reflect.call(a, "componentManager") }.getOrNull() == null) return@forEach
                val fields = generateSequence(a.javaClass as Class<*>) { it.superclass }.takeWhile { !it.name.startsWith("android") }.flatMap { it.declaredFields.asSequence() }
                    .filter { f -> f.annotations.any { it.annotationClass.java.name == "javax.inject.Inject" } }
                    .map { f ->
                        val v = runCatching { f.isAccessible = true; f.get(a) }.getOrNull()
                        DiBinding(f.genericType.let { TypeNames.of(it) }, f.name, v?.javaClass?.name, v != null, "injected").also { b -> v?.let { instances[b] = it } }
                    }.toList()
                if (fields.isNotEmpty()) out += DiGraph("hilt", "activity ${a.javaClass.simpleName} (injected fields)", fields)
            }
        }
        out += viewModelInjections("hilt") { vm -> runCatching { Class.forName(vm.javaClass.name + "_HiltModules", false, vm.javaClass.classLoader) }.isSuccess }
        return out
    }

    /**
     * The constructor parameters of each live ViewModel [isOf] the framework (Hilt: a generated
     * `_HiltModules`; Metro: `@Inject` on the class or `@AssistedInject` on the constructor) with
     * the instance each got; assisted ones (passed by the caller) marked.
     */
    private fun viewModelInjections(framework: String, isOf: (Any) -> Boolean): List<DiGraph> {
        val out = mutableListOf<DiGraph>()
        viewModelObjects().orEmpty().filter(isOf).forEach { vm ->
            val ctor = vm.javaClass.declaredConstructors.maxByOrNull { it.parameterTypes.size } ?: return@forEach
            val fields = Values.instanceFields(vm.javaClass).toMutableList()
            val cp = ConstructorParams.of(ctor)
            var unnamed = false
            val params = cp.types.mapIndexed { i, type ->
                val assisted = ctor.parameterAnnotations[i].any { it.annotationClass.java.name == "dagger.assisted.Assisted" || it.annotationClass.java.name == "dev.zacsweers.metro.Assisted" }
                // The field the constructor kept it in: the first of an assignable type.
                val field = fields.firstOrNull { ctor.parameterTypes[i].isAssignableFrom(it.type) || it.type.isAssignableFrom(ctor.parameterTypes[i]) }?.also { fields.remove(it) }
                val v = field?.let { f -> runCatching { f.isAccessible = true; f.get(vm) }.getOrNull() }
                DiBinding(TypeNames.of(type), field?.name ?: cp.names[i] ?: "parameter ${i + 1}".also { unnamed = true }, v?.javaClass?.name, v != null, if (assisted) "assisted" else "injected").also { b -> v?.let { instances[b] = it } }
            }
            out += DiGraph(framework, "viewmodel ${vm.javaClass.simpleName} ${id(vm)} (constructor)", params,
                if (unnamed) "constructor parameter names are not available (Android below API 26, or a class built without them); parameters without a matching field are numbered" else null)
        }
        return out
    }

    /** Metro graph implementations and plain Dagger components among the APK's classes (looked up once). */
    private val graphClassList: List<Pair<String, Class<*>>> by lazy {
        val apks = listOfNotNull(context.applicationInfo.sourceDir) + context.applicationInfo.splitSourceDirs.orEmpty()
        @Suppress("DEPRECATION")
        val names = apks.flatMap { apk ->
            val dex = dalvik.system.DexFile(apk)
            try { dex.entries().toList() } finally { dex.close() }
        }
            .filter { n -> n.endsWith("\$Impl") || n.substringAfterLast('.').startsWith("Dagger") }
        names.mapNotNull { n ->
            val c = runCatching { Class.forName(n, false, loader) }.getOrNull() ?: return@mapNotNull null
            when {
                DiReaders.isMetroGraph(c) -> "metro" to c
                DiReaders.isDaggerComponent(c) -> "dagger" to c
                else -> null
            }
        }
    }

    private fun graphClasses(): List<Pair<String, Class<*>>> = graphClassList

    // ---- functions ----

    private fun dtaFunctions(): Map<String, Any> = runCatching {
        @Suppress("UNCHECKED_CAST")
        Class.forName("io.yamsergey.dta.state.DtaStateBridge", true, loader).getField("functions").get(null) as Map<String, Any>
    }.getOrDefault(emptyMap())

    fun functions(): FunctionList {
        val own = dtaFunctions().values.map { f -> AppFunctionInfo(Reflect.field(f, "name") as String, "dta-state", Reflect.field(f, "description") as String, true) }
        val declared = appFunctions()
        val note = when {
            own.isEmpty() && declared.isEmpty() -> "the app registers no functions: add DtaState.function(\"name\") { … } (dta-state) for actions DTA can run"
            else -> null
        }
        return FunctionList(own + declared, note)
    }

    private fun appFunctions(): List<AppFunctionInfo> = listOf("app_functions_v2.xml", "app_functions.xml").firstNotNullOfOrNull { asset ->
        runCatching { context.assets.open(asset).bufferedReader().use { it.readText() } }.getOrNull()
    }?.let { xml ->
        AppFunctionsXml.functions(xml).map { (id, description) ->
            AppFunctionInfo(id, "appfunctions", description, false, "an AndroidX AppFunction: listed from the APK; DTA does not invoke AppFunctions yet")
        }
    }.orEmpty()

    fun invoke(id: String, args: Map<String, String>): JsonElement {
        val f = dtaFunctions()[id] ?: throw InvalidParamsException("no function $id registered with dta-state (runtime functions lists them)")
        val m = f.javaClass.methods.first { it.name == "invoke" && it.parameterTypes.size == 1 }
        return Values.render(Reflect.invoke(m, f, args))
    }

    companion object {
        const val NAME = "runtime"
        private val MUTABLE = mapOf(
            "stateflow" to "kotlinx.coroutines.flow.MutableStateFlow",
            "livedata" to "androidx.lifecycle.MutableLiveData",
            "state" to "androidx.compose.runtime.MutableState",
        )
    }
}
