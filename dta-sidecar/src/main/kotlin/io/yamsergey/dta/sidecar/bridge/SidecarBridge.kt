package io.yamsergey.dta.sidecar.bridge

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ViewTreeObserver
import java.io.File
import java.util.concurrent.Executors

/**
 * The bridge in the app's own process (feature 081, bridge contract). It holds the capture coordinator and tells it when an activity
 * of the app has drawn a frame; it does nothing until the sidecar asks and it never starts anything by itself. Created by the
 * bridge provider when the app starts (the provider runs in the main process only).
 */
class SidecarBridge private constructor(private val app: Application) {
    private val main = Handler(Looper.getMainLooper())
    private val pool = Executors.newSingleThreadExecutor { r -> Thread(r, "dta-sidecar-capture").apply { isDaemon = true } }

    val store = CaptureStore(captureDir(app))
    private val settingsFile = File(app.noBackupFilesDir, "dta/sidecar/settings.json")
    private val poster = NotificationPoster(app)
    private val counter = RequestCounter()
    private var lastVersion = -1
    /** The number of rules on the shortcuts were last published with; -1 before the first time. */
    private var shortcutRules = -1
    @Volatile private var live: Pair<io.yamsergey.dta.sidekick.network.store.NetworkStore, io.yamsergey.dta.sidekick.network.store.NetworkStore.LiveHandle>? = null
    private val ticker = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "dta-sidecar-notify").apply { isDaemon = true } }

    val notifier = Notifier(
        systemEnabled = { poster.systemEnabled },
        settingOn = { settingsFile.let { io.yamsergey.dta.sidecar.settings.SidecarSettings.fresh(it).notificationOn } },
        clock = System::currentTimeMillis,
        post = poster::post,
        cancel = poster::cancel,
    )

    /** Which activities are visible and resumed; told and read on the main thread. */
    private val seen = ActivitiesSeen<Activity>()

    val coordinator = CaptureCoordinator(
        capturer = { LayoutCapturer(app).capture() },
        store = store,
        start = { id -> startSidecar(app, id) },
        schedule = { delay, task -> val r = Runnable { task.run() }; main.postDelayed(r, delay); AutoCloseable { main.removeCallbacks(r) } },
        clock = System::currentTimeMillis,
        work = { pool.execute(it) },
        front = {
            front(
                app.applicationInfo.loadLabel(app.packageManager).toString(),
                screenOn = app.getSystemService(android.os.PowerManager::class.java)?.isInteractive != false,
                locked = app.getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked == true,
                visible = seen.visible(), covered = seen.covered(),
            )
        },
        blocked = { if (seen.covered()) "A system dialog is over ${app.applicationInfo.loadLabel(app.packageManager)}: answer it, then Capture" else null },
    )

    /** The shortcuts on the app's icon: published once, then when the number of rules on changes. On the ticker, never the main thread. */
    private fun shortcuts() {
        try {
            val on = SidecarShortcuts.rulesOn(io.yamsergey.dta.sidekick.network.NetworkRuntime.scripts.list().scripts)
            if (on == shortcutRules) return
            SidecarShortcuts.publish(app, on)
            shortcutRules = on
        } catch (e: Throwable) {
            android.util.Log.w("DtaSidecar", "shortcuts: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /** The notification counter: follows what the sidekick's store records from now on (in this process, no socket), and posts when it moved. */
    private fun tick() {
        try {
            val allowed = poster.systemEnabled && io.yamsergey.dta.sidecar.settings.SidecarSettings.fresh(settingsFile).notificationOn
            if (!allowed) {
                live?.let { (store, handle) -> store.stopLive(handle); live = null }
                notifier.update(counter.state())
                return
            }
            if (live == null) {
                val store = io.yamsergey.dta.sidekick.network.NetworkRuntime.store
                if (store != null && store.isReading) {
                    // The earlier runs are still being read (a long history takes a while): this run's entries are in memory, count those.
                    store.currentRunSnapshot().forEach(counter::accept)
                } else if (store != null) {
                    val started = store.startLive(FROM_NOW, 1_000) { entry, _, _ -> counter.accept(entry) }
                    if (started != null) {
                        live = store to started.handle
                        // What was written before the listener was there: this run's records (counting an entry twice changes nothing).
                        store.currentRunSnapshot().forEach(counter::accept)
                    }
                }
            }
            if (counter.version != lastVersion) { lastVersion = counter.version; notifier.update(counter.state()) } else notifier.flush()
        } catch (e: Throwable) {
            // The notification is a convenience: it never takes the app down.
            android.util.Log.w("DtaSidecar", "notification counter: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /** "Capture screen" from the notification: what is open now; the notification then says so (or why not). */
    fun captureFromNotification(done: () -> Unit) {
        pool.execute {
            try {
                val r = coordinator.captureNow()
                if (r.id != null && r.error == null) notifier.captured(r.id) else notifier.failed(r.error ?: "The capture failed", r.id)
            } finally { done() }
        }
    }

    /** The switch in the sidecar's settings: kept in the settings file and applied at once. */
    fun setNotification(on: Boolean) {
        io.yamsergey.dta.sidecar.settings.SidecarSettings.fresh(settingsFile).notificationOn = on
        ticker.execute { if (on) tick() else { notifier.clear(); tick() } }
    }

    private fun install() {
        ticker.scheduleWithFixedDelay({ shortcuts(); tick() }, 1, 2, java.util.concurrent.TimeUnit.SECONDS)
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                seen.resumed(activity)
                val decor = activity.window?.decorView ?: return
                val name = activity.javaClass.name
                val shown = Runnable { coordinator.onActivityShown(name) }
                // A frame has been drawn once the pre-draw pass ran and the next message is handled; a short pause lets the first content settle.
                decor.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
                    override fun onPreDraw(): Boolean {
                        decor.viewTreeObserver.removeOnPreDrawListener(this)
                        decor.postDelayed(shown, SETTLE_MS)
                        return true
                    }
                })
                decor.invalidate()
            }
            override fun onActivityCreated(a: Activity, s: Bundle?) = Unit
            override fun onActivityStarted(a: Activity) = seen.started(a)
            override fun onActivityPaused(a: Activity) = seen.paused(a)
            override fun onActivityStopped(a: Activity) = seen.stopped(a)
            override fun onActivitySaveInstanceState(a: Activity, s: Bundle) = Unit
            override fun onActivityDestroyed(a: Activity) = Unit
        })
    }

    companion object {
        private const val SETTLE_MS = 250L
        /** A journal position past any segment: the feed starts with the next record written. */
        private const val FROM_NOW = "${Int.MAX_VALUE}:0"

        @Volatile private var instance: SidecarBridge? = null

        /** Starts the bridge once; safe to call again. */
        fun install(app: Application): SidecarBridge = instance ?: synchronized(this) {
            instance ?: SidecarBridge(app).also { it.install(); instance = it }
        }

        fun get(): SidecarBridge? = instance

        /** Where the captures live: the app's files that are not backed up. Read by the sidecar's process too. */
        fun captureDir(context: Context): File = File(context.noBackupFilesDir, "dta/sidecar/captures")

        /** The sidecar's Layout with a capture. The app is in front when this runs, so the start is allowed. */
        fun startSidecar(context: Context, captureId: String) {
            val intent = Intent().setClassName(context.packageName, "io.yamsergey.dta.sidecar.ui.MainActivity")
                .putExtra("screen", "layout")
                .putExtra("captureId", captureId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            context.startActivity(intent)
        }
    }
}
