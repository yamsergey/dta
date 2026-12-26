package io.yamsergey.dta.sidekick.network

import android.content.Context
import android.os.Process
import android.util.Log
import io.yamsergey.dta.protocol.network.NetworkLibraries
import io.yamsergey.dta.protocol.rpc.CapabilityStatus
import io.yamsergey.dta.sidekick.hooks.HookAttach
import io.yamsergey.dta.sidekick.network.javaws.JavaWebSocketCapture
import io.yamsergey.dta.sidekick.network.nv.NvWebSocketCapture
import io.yamsergey.dta.sidekick.network.okhttp.OkHttpCapture
import io.yamsergey.dta.sidekick.network.script.ScriptRuntime
import io.yamsergey.dta.sidekick.network.script.ScriptStore
import io.yamsergey.dta.sidekick.network.okhttp.OkHttpWebSocketCapture
import io.yamsergey.dta.sidekick.network.store.NetworkStore
import io.yamsergey.dta.sidekick.network.store.StorageDir
import io.yamsergey.dta.sidekick.network.urlconnection.UrlConnectionCapture
import io.yamsergey.dta.sidekick.server.SidekickServer
import java.io.File

/**
 * Process-wide network capture: the store, the recorder and the per-library hooks.
 * Started from [io.yamsergey.dta.sidekick.hooks.HooksProvider] right after the agent
 * attaches — capture is observation and runs without a client (constitution v1.3.0).
 * The store exists even when hooks are unavailable, so methods answer with the stated
 * reason instead of failing.
 */
object NetworkRuntime {

    private const val TAG = "DtaNetwork"

    @Volatile
    var store: NetworkStore? = null
        private set

    /** Records into the app's history; links (feature 012) use it too. */
    @Volatile
    var recorder: NetworkRecorder? = null
        private set

    /** Pushes messages into the app's WebSocket connections (feature 020); null without hooks. */
    @Volatile
    var injector: WsInjector? = null
        private set

    /** The network scripts of this process, in run order (feature 005, protocol 4). */
    val scripts = ScriptRuntime()

    @Volatile
    var scriptStore: ScriptStore = ScriptStore(null)
        private set

    /** The computer's saved filters, as synced onto this device (feature 081 FR-014); the folder is set at [start]. */
    @Volatile
    var syncedFilters: io.yamsergey.dta.sidekick.network.filters.SyncedFiltersStore = io.yamsergey.dta.sidekick.network.filters.SyncedFiltersStore(null)
        private set

    @Volatile
    private var libraries: List<LibraryState> = NetworkLibraries.ALL.map { LibraryState(it, present = false, installFailure = null) }

    @Synchronized
    fun start(context: Context) {
        if (store != null) return
        val root = File(context.noBackupFilesDir, "dta/network")
        scriptStore = ScriptStore(root)
        syncedFilters = io.yamsergey.dta.sidekick.network.filters.SyncedFiltersStore(root)
        val created = NetworkStore(StorageDir(root), pid = Process.myPid(), warn = { android.util.Log.w("DTA", it) })
        val recorder = NetworkRecorder(created, observe = { entry ->
            io.yamsergey.dta.sidekick.ui.UiRuntime.observe(entry)
            io.yamsergey.dta.sidekick.timeline.TimelineSources.observe(entry)
        }) { name, data -> SidekickServer.sessions.publish(name, data) }
        store = created
        this.recorder = recorder
        restoreScript()
        if (!HookAttach.attached) return
        val loader = context.classLoader
        val initiators = Initiators()
        val callContexts = io.yamsergey.dta.sidekick.network.okhttp.CallContexts()
        val injector = WsInjector(recorder.pushRecorder(), io.yamsergey.dta.sidekick.util.ThreadScheduler("dta-ws-push"))
        val wsHolds = WsHolds(injector::delivery)
        val wsScripting = WsScripting(recorder, scripts, wsHolds)
        this.injector = injector
        scripts.host = ScriptPushes(injector)
        libraries = listOf(
            { OkHttpCapture.install(loader, recorder, initiators, scripts, callContexts) },
            { UrlConnectionCapture.install(recorder, initiators, scripts) },
            { OkHttpWebSocketCapture.install(loader, recorder, initiators, wsScripting, injector, callContexts) },
            { NvWebSocketCapture.install(loader, recorder, initiators, wsScripting, injector) },
            { JavaWebSocketCapture.install(loader, recorder, initiators, wsScripting, injector) },
            { NetworkCapability.probeGrpc(loader) },
            // Feature 034: captured on any engine; the probe's statement stays for a Ktor whose calls cannot be hooked.
            { io.yamsergey.dta.sidekick.network.ktor.KtorCapture.install(loader, recorder, initiators).let { s -> if (s.events.any { it.installed != null }) s else NetworkCapability.probeKtor(loader) } },
        ).zip(NetworkLibraries.ALL).map { (install, name) ->
            try {
                install()
            } catch (t: Throwable) {
                LibraryState(name, present = true, installFailure = io.yamsergey.dta.sidekick.capability.Reasons.LIBRARY_SETUP_FAILED, installFailureDetail = "${t.javaClass.name}: ${t.message}")
            }
        }
        // One line per library not fully captured, naming each hook not installed (FR-011).
        libraries.forEach { lib ->
            lib.installFailure?.let { Log.w(TAG, "${lib.name}: nothing is captured: $it (${lib.installFailureDetail})") }
            lib.events.filterNot { it.captured }.forEach { e ->
                Log.w(TAG, "${lib.name}: ${e.event} not captured: " + e.tried.joinToString("; ") { (sig, r) -> "${sig.method}${sig.descriptor}: ${r.code} ${r.describe()}" + ((r as? io.yamsergey.dta.sidekick.hooks.Hooks.Install.Failed)?.detail?.let { " ($it)" } ?: "") })
            }
        }
    }

    /**
     * Re-activates the persisted network script before any library hook exists, so the
     * first request of this process is already scripted (feature 005 FR-004), and says so
     * in the device log at every start (constitution v1.4.0, FR-019).
     */
    private fun restoreScript() {
        val stored = scriptStore.load()
        if (stored.isEmpty()) return
        scripts.restore(stored, hooksUnavailable = if (HookAttach.attached) null else HookAttach.reason)
        scripts.startLines().forEach { Log.w(TAG, it) }
    }

    /** Libraries the active script cannot reach (the Ktor client on CIO). */
    fun scriptGaps(): List<String> = NetworkCapability.scriptGaps(libraries)

    fun capability(): CapabilityStatus {
        val bounds = store?.bounds ?: io.yamsergey.dta.sidekick.network.store.StoreBounds()
        return NetworkCapability.status(HookAttach.reason, libraries, bounds, scripts.summary(), HookAttach.detail)
    }
}
