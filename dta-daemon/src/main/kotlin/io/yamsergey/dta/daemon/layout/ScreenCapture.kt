package io.yamsergey.dta.daemon.layout

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async

import io.yamsergey.dta.protocol.layout.AlignmentKind
import io.yamsergey.dta.protocol.layout.CaptureSource
import io.yamsergey.dta.protocol.layout.DegradationCodes
import io.yamsergey.dta.daemon.files.AnswerFile
import io.yamsergey.dta.protocol.answers.FileTarget
import io.yamsergey.dta.protocol.layout.LayoutCapture
import io.yamsergey.dta.protocol.layout.Rect
import io.yamsergey.dta.protocol.layout.ScreenImage
import io.yamsergey.dta.protocol.layout.ScreenImageState
import io.yamsergey.dta.protocol.layout.ScreenWindow
import io.yamsergey.dta.protocol.layout.ScreenWindowKind
import io.yamsergey.dta.protocol.rpc.DegradationMarker
import java.io.File
import java.util.Base64

/**
 * Feature 014 (contract "Daemon order", research R1–R4): the screen around an unchanged tree
 * capture — windows, image A, tree, image B, windows — so the result says when the picture
 * may not be the screen the tree describes. Image B, the closest to the tree's end, is returned.
 * Nothing runs in the app: every step is a host command.
 */
class ScreenCapture(
    /** `adb shell dumpsys <args>` stdout for the serial. */
    private val dumpsys: (serial: String, args: List<String>) -> String,
    /** `adb exec-out screencap -p` bytes; throws with the reason when it fails. */
    private val screencap: (serial: String) -> ByteArray,
    private val clock: () -> Long = System::currentTimeMillis,
    /** D-149: one line per capture saying what each step cost (the daemon passes it only when DTA_DEBUG=1). */
    private val log: ((String) -> Unit)? = null,
    private val files: AnswerFile = AnswerFile(),
) {
    suspend fun capture(serial: String, pkg: String?, output: String?, tree: suspend () -> LayoutCapture): LayoutCapture {
        val t0 = System.nanoTime()
        fun ms() = (System.nanoTime() - t0) / 1_000_000
        // D-149: the two dumpsys do not depend on each other: they run together (each is an adb process of its own).
        val (beforeRaw, policyRaw) = kotlinx.coroutines.coroutineScope {
            val w = async(Dispatchers.IO) { runCatching { dumpsys(serial, WINDOWS) } }
            val p = async(Dispatchers.IO) { runCatching { dumpsys(serial, POLICY) } }
            w.await() to p.await()
        }
        val before = beforeRaw.mapCatching { WindowDump.parse(it) }
        val policy = policyRaw.mapCatching { WindowDump.policy(it) }.getOrNull()
        val tWindows = ms()
        val statements = mutableListOf<DegradationMarker>()
        val windowsBefore = before.getOrNull()?.let { WindowDump.screenWindows(it, pkg) }

        val secure = windowsBefore?.firstOrNull { it.secure }
        val skip: Pair<ScreenImageState, String>? = when {
            before.isFailure -> ScreenImageState.NOT_TAKEN to "the windows on screen could not be read: ${before.exceptionOrNull()?.message}"
            policy?.screenOn == false -> ScreenImageState.NOT_TAKEN to "the screen is off"
            secure != null -> ScreenImageState.BLOCKED to "${secure.name} is a secure window: the system shows it black in screen captures"
            else -> null
        }
        if (policy?.screenOn == false) statements += marker(DegradationCodes.SCREEN_OFF, "the screen is off")
        if (policy?.keyguardShowing == true && policy.screenOn != false) {
            statements += marker(DegradationCodes.SCREEN_LOCKED, "the lock screen is showing: the image shows it, not the app")
        }

        val imageA = if (skip == null) runCatching { screencap(serial) } else null
        val tImageA = ms()
        val captured = tree()
        val tTree = ms()
        // D-149: image B and the windows after the tree do not depend on each other: together.
        val (imageB, afterRaw) = kotlinx.coroutines.coroutineScope {
            val b = async(Dispatchers.IO) { if (skip == null && imageA?.isSuccess == true) runCatching { screencap(serial) } else null }
            val a = async(Dispatchers.IO) { runCatching { dumpsys(serial, WINDOWS) } }
            b.await() to a.await()
        }
        val after = afterRaw.mapCatching { WindowDump.parse(it) }.getOrNull()
        log?.invoke("screen capture ${pkg ?: "-"}: dumpsys windows+policy ${tWindows} ms, screencap A +${tImageA - tWindows} ms${if (skip != null) " (skipped: ${skip.second})" else ""}, tree +${tTree - tImageA} ms, screencap B + dumpsys windows +${ms() - tTree} ms, total ${ms()} ms")
        val windows = after?.let { WindowDump.screenWindows(it, pkg) } ?: windowsBefore.orEmpty()

        val absolute = captured.source == CaptureSource.UIAUTOMATOR
        // A filtered capture carries no windows, only matches: each match says where its tree window's root is
        // (the first ancestor, or the match itself). With no match nothing can be compared: no alignment is stated.
        val roots = if (captured.filtersApplied) filteredRoots(captured.matches.orEmpty()) else null
        val aligned: ScreenAlignment.Result? = when {
            roots == null -> ScreenAlignment.align(captured.windows, windows, absolute)
            roots.none { it != null } && !absolute -> null
            else -> ScreenAlignment.align(roots, windows, absolute)
        }
        val failure = imageA?.exceptionOrNull() ?: imageB?.exceptionOrNull()
        val image = when {
            skip != null -> {
                statements += marker(if (skip.first == ScreenImageState.BLOCKED) DegradationCodes.SCREEN_BLOCKED else DegradationCodes.SCREEN_NOT_TAKEN, skip.second)
                ScreenImage(state = skip.first, reason = skip.second)
            }
            failure != null -> {
                val reason = "screencap failed: ${failure.message ?: failure.javaClass.simpleName}"
                statements += marker(DegradationCodes.SCREEN_NOT_TAKEN, reason)
                ScreenImage(state = ScreenImageState.NOT_TAKEN, reason = reason)
            }
            else -> {
                val a = imageA!!.getOrThrow()
                val b = imageB!!.getOrThrow()
                changes(windowsBefore.orEmpty(), windows, a, b)?.let { statements += marker(DegradationCodes.SCREEN_CHANGED_DURING_CAPTURE, it) }
                when (aligned?.alignment?.kind) {
                    AlignmentKind.NOT_ALIGNED -> statements += marker(DegradationCodes.SCREEN_NOT_ALIGNED, aligned.alignment.reason.orEmpty())
                    AlignmentKind.SCALED -> statements += marker(DegradationCodes.SCREEN_SCALED, "the tree's bounds are scaled by ${aligned.alignment.scale} to the image")
                    else -> {}
                }
                val size = ScreenDiff.size(b)
                ScreenImage(
                    state = ScreenImageState.PRESENT,
                    widthPx = size?.first,
                    heightPx = size?.second,
                    displayId = after?.firstOrNull { it.owner == pkg && it.visible }?.displayId ?: 0,
                    takenAtMs = clock(),
                    alignment = aligned?.alignment,
                    data = if (output == null) Base64.getEncoder().encodeToString(b) else null,
                    file = output?.let { write(it, b) },
                )
            }
        }
        val degraded = captured.degraded.orEmpty() + statements
        return captured.copy(screenImage = image, screenWindows = aligned?.windows ?: windows, degraded = degraded.ifEmpty { null })
    }

    /** One root per tree window (indices as in the unfiltered tree, null where no match names the window). */
    internal fun filteredRoots(matches: List<io.yamsergey.dta.protocol.layout.Match>): List<Rect?> {
        val roots = arrayOfNulls<Rect>((matches.maxOfOrNull { it.window } ?: -1) + 1)
        matches.forEach { if (roots[it.window] == null) roots[it.window] = it.ancestors.firstOrNull()?.bounds ?: it.node.bounds }
        return roots.toList()
    }

    /** What changed between the two looks, or null when nothing did. */
    internal fun changes(before: List<ScreenWindow>, after: List<ScreenWindow>, a: ByteArray, b: ByteArray): String? {
        val parts = mutableListOf<String>()
        val beforeKeys = before.map { it.name to it.bounds }
        val afterKeys = after.map { it.name to it.bounds }
        val beforeNames = before.map { it.name }.toSet()
        val afterNames = after.map { it.name }.toSet()
        after.filter { it.name !in beforeNames }.forEach { parts += "${it.name} appeared" }
        before.filter { it.name !in afterNames }.forEach { parts += "${it.name} closed" }
        after.filter { it.name in beforeNames && (it.name to it.bounds) !in beforeKeys }.forEach { parts += "${it.name} moved to ${it.bounds.show()}" }
        if (parts.isEmpty() && beforeKeys.sortedBy { it.toString() } != afterKeys.sortedBy { it.toString() }) parts += "the windows on screen changed"
        // The comparison only says whether the screen moved; an image it cannot read never fails the capture.
        when (val diff = runCatching { ScreenDiff.compare(a, b, after.filter { it.app }.map { it.bounds }, ignore = after.filter { isBar(it) }.map { it.bounds }) }.getOrElse { e -> e }) {
            is ScreenDiff.Result.Changed -> parts += "the app's pixels changed in ${diff.box.show()}${windowHolding(diff.box, after, before)?.let { " (in $it)" }.orEmpty()}"
            is ScreenDiff.Result.Resized -> parts += "the screen changed size from ${diff.widthA}×${diff.heightA} to ${diff.widthB}×${diff.heightB}"
            ScreenDiff.Result.Same -> {}
            is Throwable -> parts += "the two images could not be compared (${diff.message ?: diff.javaClass.simpleName}), so a change on screen during the capture may be missed"
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString("; ")
    }

    /**
     * D-277: a window already closing or animating is still listed on both looks, so no event names it, but its
     * pixels change inside its own area. The smallest app window that holds [box] (else the smallest it overlaps)
     * is the one that changed; the topmost wins a tie.
     */
    private fun windowHolding(box: Rect, after: List<ScreenWindow>, before: List<ScreenWindow>): String? {
        val candidates = (after + before.filter { b -> after.none { it.name == b.name } }).filter { it.app }
        fun holds(r: Rect) = r.left <= box.left && r.top <= box.top && r.right >= box.right && r.bottom >= box.bottom
        fun overlaps(r: Rect) = r.left < box.right && box.left < r.right && r.top < box.bottom && box.top < r.bottom
        val pick = candidates.filter { holds(it.bounds) }.ifEmpty { candidates.filter { overlaps(it.bounds) } }
        return pick.minWithOrNull(compareBy<ScreenWindow> { it.bounds.area.toLong() }.thenBy { it.zOrder })?.name
    }

    /**
     * D-307: the status bar, the navigation bar and the taskbar, as the windows list names them on screen now (a hidden bar is not in it, and
     * its strip is the app's): a clock tick there is not the app changing.
     */
    private fun isBar(w: ScreenWindow) = !w.app && w.kind == ScreenWindowKind.SYSTEM && BARS.any { w.name.startsWith(it) }

    private fun write(path: String, bytes: ByteArray): FileTarget = files.write(path, "layout.screen", "png", bytes)

    private fun marker(code: String, detail: String) = DegradationMarker("layout", "$code: $detail")

    private fun Rect.show() = "[$left,$top][$right,$bottom]"

    private companion object {
        val BARS = listOf("StatusBar", "NavigationBar", "Taskbar")
        val WINDOWS = listOf("window", "windows")
        val POLICY = listOf("window", "policy")
    }
}
