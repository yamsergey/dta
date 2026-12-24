package io.yamsergey.dta.sidekick.layout

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.PixelCopy
import android.view.View
import android.view.Window
import android.view.WindowManager
import io.yamsergey.dta.protocol.layout.Alignment
import io.yamsergey.dta.protocol.layout.AlignmentKind
import io.yamsergey.dta.protocol.layout.DegradationCodes
import io.yamsergey.dta.protocol.layout.LayoutCapture
import io.yamsergey.dta.protocol.layout.ScreenImage
import io.yamsergey.dta.protocol.layout.ScreenImageState
import io.yamsergey.dta.protocol.rpc.DegradationMarker
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Feature 081 (A9): what the app can say about taking a picture of its own screen, decided without
 * a device so each refusal is stated with its reason. The app copies its activity window with
 * PixelCopy (API 26); a secure window blocks the picture; other windows of the app are not in it
 * and are named.
 */
object ScreenshotPlan {
    /** One visible window of the app: its title, whether it is secure, whether it is an activity's window. */
    class RootInfo(val title: String, val secure: Boolean, val isActivityWindow: Boolean)

    sealed class Outcome
    class Refused(val state: ScreenImageState, val code: String, val reason: String) : Outcome() {
        fun image() = ScreenImage(state = state, reason = reason)
        fun marker() = DegradationMarker("layout", "$code: $reason")
    }
    class Take(val baseIndex: Int, val missing: List<String>) : Outcome()

    fun decide(api: Int, roots: List<RootInfo>): Outcome {
        if (api < 26) return Refused(ScreenImageState.NOT_TAKEN, DegradationCodes.SCREEN_NOT_TAKEN, "the app copies its window with PixelCopy, which needs API 26 (this device runs API $api)")
        if (roots.isEmpty()) return Refused(ScreenImageState.NOT_TAKEN, DegradationCodes.SCREEN_NOT_TAKEN, "the app has no visible window")
        roots.firstOrNull { it.secure }?.let {
            return Refused(ScreenImageState.BLOCKED, DegradationCodes.SCREEN_BLOCKED, "${it.title} is a secure window: the system shows it black in screen captures")
        }
        val base = roots.indexOfFirst { it.isActivityWindow }
        if (base < 0) return Refused(ScreenImageState.NOT_TAKEN, DegradationCodes.SCREEN_NOT_TAKEN, "none of the app's visible windows is an activity's window, which is the one that can be copied")
        return Take(base, roots.filterIndexed { i, _ -> i != base }.map { it.title })
    }
}

/**
 * Copies the app's activity window to a PNG, on request. Takes the roots on the main thread (where
 * views may be read), then waits for PixelCopy on its own thread; never holds the main thread.
 */
class Screenshot(
    private val viewCapture: ViewCapture = ViewCapture(),
    private val mainHandler: Handler = Handler(Looper.getMainLooper()),
    private val api: Int = Build.VERSION.SDK_INT,
    private val timeoutMs: Long = 3_000,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** The answer with the picture stated: its [screenImage] and any degradation; [png] is what follows as the binary attachment. */
    class Result(val capture: LayoutCapture, val png: ByteArray?)

    /** Takes the picture and puts what became of it on [capture]; never throws (the tree is still returned). */
    fun attach(capture: LayoutCapture): Result {
        val outcome = try {
            take()
        } catch (e: Throwable) {
            Taken(null, ScreenshotPlan.Refused(ScreenImageState.NOT_TAKEN, DegradationCodes.SCREEN_NOT_TAKEN, "the picture failed: ${e.javaClass.simpleName}: ${e.message?.lineSequence()?.firstOrNull()}"), emptyList())
        }
        val refused = outcome.refused
        if (refused != null) {
            return Result(capture.copy(screenImage = refused.image(), degraded = (capture.degraded.orEmpty() + refused.marker())), null)
        }
        val missing = outcome.missing
        val markers = if (missing.isEmpty()) capture.degraded else capture.degraded.orEmpty() + DegradationMarker("layout", "${DegradationCodes.SCREEN_WINDOWS_MISSING}: ${missing.joinToString(", ")}")
        return Result(capture.copy(screenImage = outcome.image, degraded = markers), outcome.png)
    }

    private class Taken(val png: ByteArray?, val refused: ScreenshotPlan.Refused?, val missing: List<String>, val image: ScreenImage? = null)

    private class Prepared(val plan: ScreenshotPlan.Outcome, val window: Window?, val bitmap: Bitmap?, val x: Int, val y: Int)

    private fun take(): Taken {
        val prepared = onMain { prepare() }
        val refused = prepared.plan as? ScreenshotPlan.Refused
        if (refused != null) return Taken(null, refused, emptyList())
        val plan = prepared.plan as ScreenshotPlan.Take
        val bitmap = prepared.bitmap!!
        try {
            val failure = copy(prepared.window!!, bitmap)
            if (failure != null) return Taken(null, ScreenshotPlan.Refused(ScreenImageState.NOT_TAKEN, DegradationCodes.SCREEN_NOT_TAKEN, failure), emptyList())
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            val png = out.toByteArray()
            val image = ScreenImage(
                state = ScreenImageState.PRESENT,
                widthPx = bitmap.width,
                heightPx = bitmap.height,
                takenAtMs = clock(),
                // Node bounds are in screen pixels; the picture starts at the window's own corner.
                alignment = Alignment(if (prepared.x == 0 && prepared.y == 0) AlignmentKind.ALIGNED else AlignmentKind.OFFSET, dx = -prepared.x, dy = -prepared.y),
            )
            return Taken(png, null, plan.missing, image)
        } finally {
            bitmap.recycle()
        }
    }

    /** On the main thread: which windows are visible, which one is copied, and the bitmap for it. */
    @android.annotation.SuppressLint("NewApi") // the plan refuses below API 26 before any PixelCopy type is touched
    private fun prepare(): Prepared {
        val roots = viewCapture.discoverRoots()
        val activities = activities()
        fun windowOf(root: View): Window? = activities.firstOrNull { it.window?.decorView === root }?.window ?: activityOf(root)?.window?.takeIf { it.decorView === root }
        val infos = roots.map { ScreenshotPlan.RootInfo(titleOf(it), isSecure(it), windowOf(it) != null) }
        val plan = ScreenshotPlan.decide(api, infos)
        if (plan !is ScreenshotPlan.Take) return Prepared(plan, null, null, 0, 0)
        val root = roots[plan.baseIndex]
        val window = windowOf(root)!!
        val where = IntArray(2).also { root.getLocationOnScreen(it) }
        val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        return Prepared(plan, window, bitmap, where[0], where[1])
    }

    /** Null when copied; else why not. */
    @android.annotation.SuppressLint("NewApi")
    private fun copy(window: Window, bitmap: Bitmap): String? {
        val thread = HandlerThread("dta-screenshot").apply { start() }
        try {
            val latch = CountDownLatch(1)
            var code = -1
            PixelCopy.request(window, bitmap, { result -> code = result; latch.countDown() }, Handler(thread.looper))
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) return "the system did not answer the copy of the window within ${timeoutMs} ms"
            return when (code) {
                PixelCopy.SUCCESS -> null
                PixelCopy.ERROR_SOURCE_NO_DATA -> "the window has not drawn a frame yet"
                PixelCopy.ERROR_SOURCE_INVALID -> "the window is not valid for a copy (it is hidden or gone)"
                PixelCopy.ERROR_TIMEOUT -> "the system timed out copying the window"
                PixelCopy.ERROR_DESTINATION_INVALID -> "the picture buffer was not valid"
                else -> "the copy of the window failed (code $code)"
            }
        } finally {
            thread.quitSafely()
        }
    }

    private fun <T> onMain(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val latch = CountDownLatch(1)
        var result: kotlin.Result<T>? = null
        mainHandler.post { result = runCatching(block); latch.countDown() }
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) throw IllegalStateException("the main thread did not run the screenshot step within ${timeoutMs} ms")
        return result!!.getOrThrow()
    }

    private fun isSecure(root: View): Boolean =
        ((root.layoutParams as? WindowManager.LayoutParams)?.flags ?: 0) and WindowManager.LayoutParams.FLAG_SECURE != 0

    private fun titleOf(root: View): String =
        ((root.layoutParams as? WindowManager.LayoutParams)?.title?.toString()?.takeIf { it.isNotBlank() }) ?: root.javaClass.simpleName

    /** The app's live activities (the activity thread's records): a window's decor view does not lead back to its activity on newer Android (its context is a DecorContext). */
    @Suppress("UNCHECKED_CAST")
    private fun activities(): List<Activity> = try {
        val thread = Class.forName("android.app.ActivityThread")
        val current = thread.getMethod("currentActivityThread").invoke(null)
        val records = thread.getDeclaredField("mActivities").apply { isAccessible = true }.get(current) as? Map<Any, Any>
        records?.values?.mapNotNull { record -> record.javaClass.getDeclaredField("activity").apply { isAccessible = true }.get(record) as? Activity } ?: emptyList()
    } catch (_: Throwable) {
        emptyList()
    }

    private fun activityOf(view: View): Activity? {
        var context: Context? = view.context
        while (context is ContextWrapper) {
            if (context is Activity) return context
            context = context.baseContext
        }
        return null
    }
}
