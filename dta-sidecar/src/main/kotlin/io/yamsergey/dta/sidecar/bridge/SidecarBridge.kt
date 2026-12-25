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
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "dta-sidecar-capture").apply { isDaemon = true } }

    val store = CaptureStore(captureDir(app))

    val coordinator = CaptureCoordinator(
        capturer = { LayoutCapturer(app).capture() },
        store = store,
        start = { id -> startSidecar(app, id) },
        schedule = { delay, task -> val r = Runnable { task.run() }; main.postDelayed(r, delay); AutoCloseable { main.removeCallbacks(r) } },
        clock = System::currentTimeMillis,
        work = { io.execute(it) },
    )

    private fun install() {
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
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
            override fun onActivityStarted(a: Activity) = Unit
            override fun onActivityPaused(a: Activity) = Unit
            override fun onActivityStopped(a: Activity) = Unit
            override fun onActivitySaveInstanceState(a: Activity, s: Bundle) = Unit
            override fun onActivityDestroyed(a: Activity) = Unit
        })
    }

    companion object {
        private const val SETTLE_MS = 250L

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
