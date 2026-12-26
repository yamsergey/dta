package io.yamsergey.dta.sidecar

import android.content.Context
import android.os.Handler
import android.os.Looper
import io.yamsergey.dta.protocol.network.BodyPart
import io.yamsergey.dta.protocol.network.NetworkEntryDetail
import io.yamsergey.dta.protocol.network.NetworkPage
import io.yamsergey.dta.protocol.network.NetworkQuery
import io.yamsergey.dta.sidecar.link.BodyChunk
import io.yamsergey.dta.sidecar.link.EventHub
import io.yamsergey.dta.sidecar.link.FeedListener
import io.yamsergey.dta.sidecar.link.LinkNetworkApi
import io.yamsergey.dta.sidecar.link.LinkState
import io.yamsergey.dta.sidecar.link.LinkStatus
import io.yamsergey.dta.sidecar.link.NetworkApi
import io.yamsergey.dta.sidecar.link.RecordedNetworkApi
import io.yamsergey.dta.sidecar.link.RecordedRun
import io.yamsergey.dta.sidecar.link.LinkScriptsApi
import io.yamsergey.dta.sidecar.link.RecordedScriptsApi
import io.yamsergey.dta.sidecar.link.ScriptsApi
import io.yamsergey.dta.protocol.network.ScriptInfo
import io.yamsergey.dta.protocol.network.ScriptOrigin
import io.yamsergey.dta.sidecar.link.SidekickLink
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * What the sidecar's screens share in its process (`:dta`): the one link to the app's sidekick, the answers it gives
 * (the running app's, or what the app recorded while it is not running), one worker thread for calls and the main
 * thread's handler. Created on first use; nothing runs in the app's process because of it.
 */
class SidecarSession private constructor(val context: Context) {
    val events = EventHub()
    private val listeners = CopyOnWriteArrayList<(LinkStatus) -> Unit>()
    private val main = Handler(Looper.getMainLooper())

    /** One thread for everything that asks the app: calls never overlap and never run on the main thread. */
    val worker: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "dta-sidecar-io").apply { isDaemon = true } }

    val link: SidekickLink = SidekickLink.create(
        context, io.yamsergey.dta.sidekick.BuildConfig.BUILD,
        onStatus = { status ->
            if (status.state == LinkState.NOT_RUNNING) stale.appGone()
            main.post { listeners.forEach { it(status) } }
        },
        onEvent = events::dispatch,
    )

    private val root = File(context.noBackupFilesDir, "dta/network")
    private val liveApi = LinkNetworkApi({ method, params, timeout -> link.call(method, params, timeout) }, events)
    private val recordedApi = RecordedNetworkApi { link.recordedRun() ?: RecordedRun.open(root) }

    /** The running app's answers while it answers, else what it recorded. */
    val network: NetworkApi = object : NetworkApi {
        private val current: NetworkApi get() = if (link.status.state == LinkState.RUNNING) liveApi else recordedApi
        override val recorded: Boolean get() = current.recorded
        override fun list(query: NetworkQuery): NetworkPage = current.list(query)
        override fun entry(id: String, around: String?, limit: Int?): NetworkEntryDetail = current.entry(id, around, limit)
        override fun bodyRange(id: String, part: BodyPart, offset: Long, length: Long): BodyChunk = current.bodyRange(id, part, offset, length)
        override fun openFeed(listener: FeedListener): AutoCloseable? = current.openFeed(listener)
    }

    private val liveScripts = LinkScriptsApi({ method, params, timeout -> link.call(method, params, timeout) }, events)
    private val recordedScripts = RecordedScriptsApi { link.recordedRun()?.scripts() ?: RecordedRun.scriptsIn(root) }

    /** The running app's scripts (rules among them), or the stored ones read-only while it is not running. */
    val scripts: ScriptsApi = object : ScriptsApi {
        private val current: ScriptsApi get() = if (link.status.state == LinkState.RUNNING) liveScripts else recordedScripts
        override val recorded: Boolean get() = current.recorded
        override val paused: Boolean get() = link.status.state == LinkState.PAUSED
        override fun list(): List<ScriptInfo> = current.list()
        override fun source(id: String): String? = current.source(id)
        override fun set(name: String, source: String, origin: ScriptOrigin): ScriptInfo = current.set(name, source, origin)
        override fun enable(id: String, on: Boolean): ScriptInfo = current.enable(id, on)
        override fun remove(id: String) = current.remove(id)
        override fun onChanged(listener: (List<ScriptInfo>) -> Unit): AutoCloseable? = current.onChanged(listener)
    }

    private val liveFilters = io.yamsergey.dta.sidecar.link.LinkFiltersApi({ method, params, timeout -> link.call(method, params, timeout) }, events)
    private val fileFilters = io.yamsergey.dta.sidecar.link.RecordedFiltersApi(root)

    /** The computer's saved filters: through the link while the app runs, from the device's file while it does not. */
    val filters: io.yamsergey.dta.sidecar.link.FiltersApi = object : io.yamsergey.dta.sidecar.link.FiltersApi {
        private val current: io.yamsergey.dta.sidecar.link.FiltersApi get() = if (link.status.state == LinkState.RUNNING) liveFilters else fileFilters
        override val recorded: Boolean get() = current.recorded
        override fun read() = current.read()
        override fun onChanged(listener: (io.yamsergey.dta.protocol.network.SyncedFilters) -> Unit) = liveFilters.onChanged(listener)
    }

    /** What this phone turned off of them: the sidecar's own file, never the computer's. */
    val savedOff: io.yamsergey.dta.sidecar.ui.network.OffStore = object : io.yamsergey.dta.sidecar.ui.network.OffStore {
        override fun read(): Set<String> = settings.savedFiltersOff
        override fun write(words: Set<String>) { settings.savedFiltersOff = words }
    }

    private val liveData = io.yamsergey.dta.sidecar.link.LinkDataApi { method, params, timeout -> link.call(method, params, timeout) }
    private val fileData = io.yamsergey.dta.sidecar.link.FileDataApi(context)

    /** The running app's data through the link, or its files read-only while it is not running. */
    val data: io.yamsergey.dta.sidecar.link.DataApi = object : io.yamsergey.dta.sidecar.link.DataApi {
        private val current: io.yamsergey.dta.sidecar.link.DataApi get() = if (link.status.state == LinkState.RUNNING) liveData else fileData
        override val recorded: Boolean get() = current.recorded
        override val paused: Boolean get() = link.status.state == LinkState.PAUSED
        override fun list() = current.list()
        override fun readPrefs(store: String) = current.readPrefs(store)
        override fun setPref(store: String, key: String, value: String, type: io.yamsergey.dta.protocol.data.PrefType) = current.setPref(store, key, value, type)
        override fun schema(store: String) = current.schema(store)
        override fun query(store: String, sql: String, offset: Int, limit: Int) = current.query(store, sql, offset, limit)
        override fun exec(store: String, sql: String) = current.exec(store, sql)
    }

    /** The running app's ViewModels; none to read while it is not running. */
    val runtime: io.yamsergey.dta.sidecar.link.RuntimeApi = io.yamsergey.dta.sidecar.link.LinkRuntimeApi({ method, params, timeout -> link.call(method, params, timeout) }, { link.status.state == LinkState.RUNNING })

    val settings = io.yamsergey.dta.sidecar.settings.SidecarSettings.of(context)

    val processes = io.yamsergey.dta.sidecar.link.AppProcesses(context)

    /** Removes the app's notification when its process is gone; also now, at the sidecar's own start. */
    val stale = io.yamsergey.dta.sidecar.link.StaleNotification({ processes.pidOf(context.packageName) }) {
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager)?.cancel(io.yamsergey.dta.sidecar.bridge.NotificationPoster.ID)
    }

    /** Lives as long as the sidecar's process, across activities: which run of the app was last shown. */
    val runs = io.yamsergey.dta.sidecar.link.RunWatch({ settings.openRunPid }, { settings.openRunPid = it })

    val appLabel: String = context.applicationInfo.loadLabel(context.packageManager).toString()

    fun onStatus(listener: (LinkStatus) -> Unit): AutoCloseable {
        listeners += listener
        return AutoCloseable { listeners -= listener }
    }

    /** Told by a screen when it is pushed over its section (true) and when it goes (false): the activity's top bar steps aside. */
    @Volatile var onPushed: ((Boolean) -> Unit)? = null

    fun runOnMain(block: () -> Unit) { main.post(block) }

    init {
        stale.appGone()
    }

    companion object {
        @Volatile private var instance: SidecarSession? = null

        fun get(context: Context): SidecarSession = instance ?: synchronized(this) {
            instance ?: SidecarSession(context.applicationContext).also { instance = it }
        }
    }
}
