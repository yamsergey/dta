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
        onStatus = { status -> main.post { listeners.forEach { it(status) } } },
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
        override fun entry(id: String): NetworkEntryDetail = current.entry(id)
        override fun bodyRange(id: String, part: BodyPart, offset: Long, length: Long): BodyChunk = current.bodyRange(id, part, offset, length)
        override fun openFeed(listener: FeedListener): AutoCloseable? = current.openFeed(listener)
    }

    val settings = io.yamsergey.dta.sidecar.settings.SidecarSettings.of(context)

    val appLabel: String = context.applicationInfo.loadLabel(context.packageManager).toString()

    fun onStatus(listener: (LinkStatus) -> Unit): AutoCloseable {
        listeners += listener
        return AutoCloseable { listeners -= listener }
    }

    fun runOnMain(block: () -> Unit) { main.post(block) }

    companion object {
        @Volatile private var instance: SidecarSession? = null

        fun get(context: Context): SidecarSession = instance ?: synchronized(this) {
            instance ?: SidecarSession(context.applicationContext).also { instance = it }
        }
    }
}
