package io.yamsergey.dta.studio.layout

import io.yamsergey.dta.client.DaemonClient
import io.yamsergey.dta.present.layout.LayoutTree
import io.yamsergey.dta.present.layout.Outline
import io.yamsergey.dta.present.layout.ScreenHit
import io.yamsergey.dta.present.layout.ScreenPick
import io.yamsergey.dta.present.layout.outline
import io.yamsergey.dta.present.layout.SearchResult
import io.yamsergey.dta.present.layout.TreeSearch
import io.yamsergey.dta.present.layout.RefreshPolicy
import io.yamsergey.dta.studio.ContextController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/** Everything the Layout view shows. */
data class LayoutViewState(
    val device: String? = null,
    val app: String? = null,
    /** The tree as shown (containers hidden or not); [capture] is the whole capture. */
    val tree: LayoutTree? = null,
    val capture: LayoutTree? = null,
    /** Feature 057: layout-only containers hidden from the shown tree. */
    val hideContainers: Boolean = true,
    /** Feature 057: Auto follows the app's screen changes; Manual waits for Refresh. */
    val refresh: RefreshPolicy.Mode = RefreshPolicy.Mode.MANUAL,
    /** The line under the Refresh choice, and whether it is a caveat. */
    val reason: Pair<String, Boolean> = "" to false,
    /** When the shown capture was taken (epoch ms), and its main-thread time. */
    val capturedAt: Long? = null,
    val mainThreadMs: Long? = null,
    /** "<package> is in front of <app>" (US4). */
    val front: String? = null,
    val expanded: Set<List<Int>> = emptySet(),
    val selected: List<Int>? = null,
    val search: SearchResult? = null,
    val hideNonMatching: Boolean = false,
    /** Why the selection is gone after a refresh. */
    val note: String? = null,
    val loading: Boolean = false,
    val error: String? = null,
    /** Feature 014: the screen pane is shown, so captures take the picture. */
    val screenShown: Boolean = true,
    /** What is under the pointer on the picture. */
    val hover: ScreenHit? = null,
    /** The last click on the picture: the nodes under it and which one is selected. */
    val pick: Pick? = null,
    /** 079: Android froze the app in the background; nothing is captured, and the view shows the paused empty state. */
    val paused: Boolean = false,
) {
    /** The selected node's outline on the picture. */
    val outline: Outline? get() = selected?.let { tree?.outline(it) }

    data class Pick(val paths: List<List<Int>>, val index: Int)
}

/** Feature 057: what the Layout view remembers per project. */
interface LayoutPrefs {
    var hideContainers: Boolean
    var autoRefresh: Boolean

    class InMemory(override var hideContainers: Boolean = true, override var autoRefresh: Boolean = false) : LayoutPrefs
}

/**
 * The Layout view's source (FR-011/012): `layout.tree` for the context's device and app, always
 * the full capture (feature 057: composition detail; the level choice is for agents), taken when
 * the view is shown, on Refresh, and — in Auto — after the app's screen-change signal, as
 * [RefreshPolicy] says. Nothing is captured or watched while the view is hidden. Works for apps
 * without DTA too (the fallback).
 */
class LayoutController(
    private val context: ContextController,
    private val scope: CoroutineScope,
    private val prefs: LayoutPrefs = LayoutPrefs.InMemory(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val mutable = MutableStateFlow(
        LayoutViewState(hideContainers = prefs.hideContainers, refresh = if (prefs.autoRefresh) RefreshPolicy.Mode.AUTO else RefreshPolicy.Mode.MANUAL),
    )
    val state: StateFlow<LayoutViewState> = mutable.asStateFlow()
    private var capture: Job? = null
    private var watching: Job? = null
    private var scheduled: Job? = null
    @Volatile private var active = false
    @Volatile private var stale = true
    private val policy = RefreshPolicy().apply { mode = mutable.value.refresh }

    init {
        scope.launch {
            context.state
                .map { Target(it.device, it.app, it.generation, context.client, it.connection == io.yamsergey.dta.present.context.Connection.NO_DTA, it.connection == io.yamsergey.dta.present.context.Connection.PAUSED) }
                .distinctUntilChanged()
                .collect { t ->
                    val moved = mutable.value.device != t.device || mutable.value.app != t.app
                    mutable.update {
                        (if (moved) LayoutViewState(device = t.device, app = t.app, hideContainers = it.hideContainers, refresh = it.refresh, hideNonMatching = it.hideNonMatching) else it)
                            .let { s -> if (t.paused) s.copy(paused = true, loading = false, error = null) else s.copy(paused = false) }
                    }
                    // 079: a capture under way when the app was frozen has nothing to answer: it is dropped, not shown as a failure.
                    if (t.paused) { capture?.cancel(); scheduled?.cancel() }
                    stale = true
                    synchronized(policy) {
                        if (moved) policy.reset()
                        policy.signal = when {
                            t.paused -> RefreshPolicy.Signal.PAUSED
                            t.noDta -> RefreshPolicy.Signal.NO_DTA
                            policy.signal == RefreshPolicy.Signal.NO_DTA || policy.signal == RefreshPolicy.Signal.PAUSED -> RefreshPolicy.Signal.WAITING
                            else -> policy.signal
                        }
                    }
                    watch(t)
                    if (active && !t.paused) refresh("the app, device or connection changed (context generation ${t.generation})")
                    reason()
                }
        }
        scope.launch {
            context.state.map { it.inFront to it.frontLine }.distinctUntilChanged().collect { (pkg, line) ->
                synchronized(policy) { policy.inFront = pkg }
                mutable.update { it.copy(front = line) }
                reason()
                schedule()
            }
        }
    }

    private companion object { val LOG = com.intellij.openapi.diagnostic.Logger.getInstance(LayoutController::class.java) }

    private data class Target(val device: String?, val app: String?, val generation: Int, val client: DaemonClient?, val noDta: Boolean, val paused: Boolean = false)

    /** The view became visible ([on]) or hidden; showing it captures a stale screen. */
    fun setActive(on: Boolean) {
        active = on
        synchronized(policy) { policy.shown = on }
        watch(null)
        if (on && stale) refresh("the tab was shown")
        if (!on) scheduled?.cancel()
    }

    /** Feature 057: Auto or Manual, remembered for the project. */
    fun setRefreshMode(mode: RefreshPolicy.Mode) {
        prefs.autoRefresh = mode == RefreshPolicy.Mode.AUTO
        synchronized(policy) { policy.mode = mode }
        mutable.update { it.copy(refresh = mode) }
        reason()
        schedule()
    }

    /** Feature 057: hides or shows layout-only containers in the shown tree, from the same capture. */
    fun setHideContainers(on: Boolean) {
        prefs.hideContainers = on
        mutable.update { s ->
            val shown = s.capture?.visible(on)
            val selected = s.selected?.takeIf { shown?.node(it) != null }
            s.copy(hideContainers = on, tree = shown, selected = selected, search = s.search?.let { r -> shown?.let { TreeSearch.find(it, r.query) } }, hover = null, pick = null)
        }
    }

    /** Subscribes to the app's screen signal while the view is shown and the app has DTA; else stops. */
    private fun watch(target: Target?) {
        val s = mutable.value
        val client = context.client
        val noDta = context.state.value.connection == io.yamsergey.dta.present.context.Connection.NO_DTA
        val paused = context.state.value.connection == io.yamsergey.dta.present.context.Connection.PAUSED
        if (target != null) watching?.cancel()
        if (!active || client == null || s.device == null || s.app == null || noDta || paused) {
            watching?.cancel(); watching = null
            return
        }
        if (watching?.isActive == true) return
        val params = JsonObject(mapOf("device" to JsonPrimitive(s.device), "app" to JsonPrimitive(s.app)))
        watching = scope.launch {
            runCatching {
                client.layoutChanges(params).collect { data ->
                    if (data["selection"] != null) return@collect
                    val state = (data["state"] as? JsonPrimitive)?.content
                    synchronized(policy) {
                        if (state != null) {
                            val was = policy.signal
                            policy.signal = when (state) {
                                io.yamsergey.dta.protocol.layout.ScreenSignal.WATCHING -> RefreshPolicy.Signal.WATCHING
                                io.yamsergey.dta.protocol.layout.ScreenSignal.UNSUPPORTED -> RefreshPolicy.Signal.UNSUPPORTED
                                else -> RefreshPolicy.Signal.RECONNECTING
                            }
                            // D-155: the app is reachable again after it was not (a new process: `am start -S`). Its screen was drawn before the
                            // watch was armed, so no change will be signalled: the shown capture is the old process's. Reaching it again is a change.
                            if (was == RefreshPolicy.Signal.RECONNECTING && policy.signal == RefreshPolicy.Signal.WATCHING) {
                                policy.changed(clock(), listOf("the app is reachable again")); LOG.info("layout: the app is reachable again (RECONNECTING to WATCHING)")
                                // D-194b (057, decision 2026-12-12): an app restart is the one change Manual captures for, once.
                                if (policy.mode == RefreshPolicy.Mode.MANUAL) restartCapture = true
                            }
                        } else {
                            // D-149: when the signal reached this computer, not the device's `at` (another clock: an emulator's was 359 ms ahead,
                            // which added that much to the debounce, and a clock behind made the change look older than the last capture).
                            val at = clock()
                            val why = (data["reasons"] as? kotlinx.serialization.json.JsonArray)?.map { (it as JsonPrimitive).content }.orEmpty()
                            policy.changed(at, why, deviceAt = (data["at"] as? JsonPrimitive)?.content?.toLongOrNull())
                        }
                    }
                    reason()
                    if (restartCapture) { restartCapture = false; refresh("the app restarted (Manual captures once)") } else schedule()
                }
            }
        }
    }

    @Volatile private var restartCapture = false

    /** Arms the next Auto capture when one is due. */
    private fun schedule() {
        val due = synchronized(policy) { policy.due(clock()) } ?: return
        scheduled?.cancel()
        scheduled = scope.launch {
            kotlinx.coroutines.delay((due - clock()).coerceAtLeast(0))
            val now = synchronized(policy) { policy.due(clock()) }
            if (now != null && now <= clock()) refresh(synchronized(policy) { if (policy.retryDue) "the last capture failed, tried again" else "screen change signal (${policy.pendingReasons.joinToString(", ")})" }) else schedule()
        }
    }

    /** Why the last capture started (what the debug log says too). */
    @Volatile internal var lastCaptureWhy: String = ""

    private fun reason() {
        val line = synchronized(policy) { policy.line(clock()) }
        mutable.update { it.copy(reason = line) }
    }

    fun refresh(why: String = "by hand") {
        val client = context.client ?: return
        val s = mutable.value
        val device = s.device ?: return
        // 079: Android froze the app: nothing to read until it is opened again (the view says so; no capture error).
        if (s.paused) { LOG.info("layout capture skipped: the app is paused ($why)"); reason(); return }
        stale = false
        capture?.cancel()
        scheduled?.cancel()
        synchronized(policy) { policy.captureStarted(clock()) }
        lastCaptureWhy = why
        LOG.info("layout capture start: $why")
        mutable.update { it.copy(loading = true, error = null) }
        capture = scope.launch {
            val params = JsonObject(
                listOfNotNull("device" to JsonPrimitive(device), s.app?.let { "app" to JsonPrimitive(it) }).toMap() +
                    ("detail" to JsonPrimitive("composition")) +
                    // 077 R4: the plugin reads the whole tree, with chains as deltas that dta-present rebuilds.
                    ("form" to JsonPrimitive("detailed")) +
                    (if (s.screenShown) mapOf("screen" to JsonPrimitive(true)) else emptyMap()),
            )
            runCatching { client.call("layout.tree", params).result.jsonObject }
                .onSuccess { result ->
                    val mainMs = (result["mainThreadMs"] as? JsonPrimitive)?.content?.toLongOrNull()
                    val at = clock()
                    // A capture that says the screen changed while it ran is followed by another (Auto only).
                    LOG.info("layout capture done: mainMs=${(result["mainThreadMs"] as? JsonPrimitive)?.content} lookedAtMs=${(result["lookedAtMs"] as? JsonPrimitive)?.content} degraded=${(result["degraded"] as? kotlinx.serialization.json.JsonArray)?.joinToString(" | ") { ((it as? JsonObject)?.get("reason") as? JsonPrimitive)?.content.orEmpty() }}")
                    val moving = (result["degraded"] as? kotlinx.serialization.json.JsonArray)?.any {
                        ((it as? JsonObject)?.get("reason") as? JsonPrimitive)?.content?.startsWith(io.yamsergey.dta.protocol.layout.DegradationCodes.SCREEN_CHANGED_DURING_CAPTURE) == true
                    } == true
                    // D-189 (057 timeout edge): the daemon fell back to uiautomator because the app's own capture failed (a
                    // timeout on a blocked main thread): the app has DTA and answered. That is a failed capture, not "no DTA".
                    val failedReason = (result["fallbackReason"] as? JsonPrimitive)?.content
                        ?.takeIf { result["source"]?.let { (it as JsonPrimitive).content } == "uiautomator" && context.state.value.connection != io.yamsergey.dta.present.context.Connection.NO_DTA }
                    if (failedReason != null) {
                        synchronized(policy) { policy.captureFailed(clock(), slow = true) }
                        mutable.update { it.copy(loading = false, error = failedReason) }
                        reason()
                        schedule()
                        return@onSuccess
                    }
                    synchronized(policy) {
                        policy.captureDone(at, mainMs, (result["lookedAtMs"] as? JsonPrimitive)?.content?.toLongOrNull())
                        // The app's own capture (sidekick) ends what a capture by uiautomator said (D-143): the app has DTA.
                        if (result["source"]?.let { (it as JsonPrimitive).content } == "uiautomator") policy.signal = RefreshPolicy.Signal.NO_DTA
                        else if (policy.signal == RefreshPolicy.Signal.NO_DTA && context.state.value.connection != io.yamsergey.dta.present.context.Connection.NO_DTA) policy.signal = RefreshPolicy.Signal.WAITING
                        if (moving && policy.mode == RefreshPolicy.Mode.AUTO) policy.changed(at, listOf("during the capture"))
                    }
                    val full = LayoutTree.of(result)
                    mutable.update { captured(it, full).copy(capturedAt = at, mainThreadMs = mainMs) }
                    reason()
                    schedule()
                }
                .onFailure { e ->
                    synchronized(policy) { policy.captureFailed(clock(), slow = e !is kotlinx.coroutines.CancellationException) }
                    if (e !is kotlinx.coroutines.CancellationException) {
                        mutable.update { it.copy(loading = false, error = e.message ?: e.javaClass.simpleName) }
                        reason()
                        schedule()
                    }
                }
        }
    }

    /** The new capture with the selection, expansion and search carried over. */
    private fun captured(old: LayoutViewState, full: LayoutTree): LayoutViewState {
        val tree = full.visible(old.hideContainers)
        val previous = old.tree
        val reselected = if (previous != null && old.selected != null) TreeSearch.reselect(previous, old.selected, tree) else null
        val search = old.search?.let { TreeSearch.find(tree, it.query) }
        val selected = reselected?.path
        val expanded = (if (previous == null) tree.initiallyExpanded else old.expanded) +
            ancestors(selected) + search?.ancestors.orEmpty()
        return old.copy(tree = tree, capture = full, selected = selected, note = reselected?.note, search = search, expanded = expanded, loading = false, error = null, hover = null, pick = null)
    }

    /** A selection made anywhere (the tree, an agent) ends the hover: the pointer is not on what was selected, and its old label must not stay under the picture (D-158). */
    fun select(path: List<Int>?) = mutable.update { it.copy(selected = path, note = null, expanded = it.expanded + ancestors(path), pick = null, hover = null) }

    /** Shows or hides the screen pane; showing it recaptures when the capture has no picture. */
    fun setScreenShown(on: Boolean) {
        mutable.update { it.copy(screenShown = on) }
        if (on && mutable.value.tree?.screen == null && active) refresh("the screen pane was switched on")
    }

    /** The pointer is over image pixel ([x], [y]), or left the picture (null). */
    fun hover(x: Double?, y: Double? = null) = mutable.update { s ->
        val tree = s.tree
        s.copy(hover = if (x == null || y == null || tree == null) null else ScreenPick.at(tree, x, y))
    }

    /** A click on the picture: the deepest element under it, or why there is none. */
    fun pick(x: Double, y: Double) = mutable.update { s ->
        val tree = s.tree ?: return@update s
        when (val hit = ScreenPick.at(tree, x, y)) {
            is ScreenHit.Nodes -> {
                val first = hit.paths.first()
                s.copy(selected = first, note = null, expanded = s.expanded + ancestors(first), pick = LayoutViewState.Pick(hit.paths, 0))
            }
            else -> s.copy(selected = null, note = hit.statement, pick = null)
        }
    }

    /** The next element under the last click, from the deepest up to the window root, then round. */
    fun nextUnderPointer() = mutable.update { s ->
        val pick = s.pick ?: return@update s
        val next = pick.copy(index = (pick.index + 1) % pick.paths.size)
        val path = next.paths[next.index]
        s.copy(selected = path, note = null, expanded = s.expanded + ancestors(path), pick = next)
    }

    fun setExpanded(path: List<Int>, expanded: Boolean) =
        mutable.update { it.copy(expanded = if (expanded) it.expanded + listOf(path) else it.expanded - listOf(path)) }

    fun search(query: String) = mutable.update { s ->
        val tree = s.tree
        if (query.isBlank() || tree == null) s.copy(search = null)
        else TreeSearch.find(tree, query).let { r -> s.copy(search = r, expanded = s.expanded + r.ancestors) }
    }

    fun setHideNonMatching(on: Boolean) = mutable.update { it.copy(hideNonMatching = on) }

    fun nextMatch() = mutable.value.search?.next(mutable.value.selected)?.let { select(it) }

    fun previousMatch() = mutable.value.search?.previous(mutable.value.selected)?.let { select(it) }

    private fun ancestors(path: List<Int>?): Set<List<Int>> = path?.let { p -> (1 until p.size).map { p.take(it) }.toSet() }.orEmpty()
}
