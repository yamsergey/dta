package io.yamsergey.dta.sidekick.input

import android.app.Activity
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import io.yamsergey.dta.protocol.timeline.Kinds
import io.yamsergey.dta.protocol.timeline.SourceStatus
import io.yamsergey.dta.protocol.timeline.Sources
import io.yamsergey.dta.protocol.ui.SourceState
import io.yamsergey.dta.shim.EntryHandler
import io.yamsergey.dta.shim.ExitHandler
import io.yamsergey.dta.sidekick.hooks.Hooks
import io.yamsergey.dta.sidekick.timeline.HandlingScope
import io.yamsergey.dta.sidekick.timeline.TimelineBuffer

/**
 * Clicks on Views and back (feature 016 US7, research R3, R6): ENTRY/EXIT hooks on the methods
 * that run the app's handlers. The entry records the input and opens a [scope]; the exit closes
 * it. Observes only: the click is the app's own, never generated. Never throws into the app.
 */
class InputRecorder(
    private val buffer: TimelineBuffer,
    private val scope: HandlingScope,
    /** The journal's id of the window a root view belongs to (015), when it knows it. */
    private val windowIdOf: (View) -> String? = { null },
    /** 077 R7: lifts no click handler took; its hook goes in the one reload of View with the click hooks. */
    private val touches: TouchRecorder? = null,
) {
    private val failures = LinkedHashMap<String, String>()

    /**
     * Each class's entry and exit hooks go in one class reload: View's second reload alone held
     * the app's start for 290 ms on the main thread (the first, 65 ms).
     */
    fun install(loader: ClassLoader?) {
        val view = Hooks.together(
            View::class.java,
            Hooks.Spec.entry("performClick", "()Z", EntryHandler { self, _ -> guard { clicked(self as View) } }),
            Hooks.Spec.exit("performClick", "()Z", ExitHandler { r -> guard { scope.exit() }; r }),
            *listOfNotNull(touches?.spec()).toTypedArray(),
        )
        hook("View#performClick", view[0])
        hook("View#performClick exit", view[1])
        if (touches != null) hook("Touch", view[2])
        val dispatcher = runCatching { Class.forName(DISPATCHER, false, loader) }.getOrNull()
        if (dispatcher != null) {
            pair("OnBackPressedDispatcher#onBackPressed", dispatcher, "onBackPressed", "()V", EntryHandler { _, _ -> guard { back("dispatcher") } }, ExitHandler { r -> guard { closeBack() }; r })
        }
        // AndroidX activity 1.12+ hands back to the navigationevent library, not always to onBackPressed.
        val input = runCatching { Class.forName(NAVIGATION_EVENT_INPUT, false, loader) }.getOrNull()
        if (input != null) {
            pair("NavigationEventInput#dispatchOnBackCompleted", input, "dispatchOnBackCompleted", "()V", EntryHandler { _, _ -> guard { back("navigation-event") } }, ExitHandler { r -> guard { closeBack() }; r })
        }
        pair("Activity#onBackPressed", Activity::class.java, "onBackPressed", "()V", EntryHandler { _, _ -> guard { back("activity") } }, ExitHandler { r -> guard { closeBack() }; r })
    }

    private fun pair(name: String, cls: Class<*>, method: String, descriptor: String, entry: EntryHandler, exit: ExitHandler) {
        val (e, x) = Hooks.together(cls, Hooks.Spec.entry(method, descriptor, entry), Hooks.Spec.exit(method, descriptor, exit))
        hook(name, e)
        hook("$name exit", x)
    }

    /** Why Compose clicks are not recorded, when they are not (set by the Compose recorder). */
    @Volatile
    var composeFailure: String? = null

    /** Feature 044: what this foundation version's click path leaves out. */
    @Volatile
    var composeLimit: String? = null

    private fun detail() = DETAIL + (composeLimit?.let { "; $it" } ?: "") + (touches?.let { "; " + TouchCorrelator.statusDetail(it.correlator.touchesSecure) } ?: "")

    fun status(): SourceStatus {
        composeFailure?.let { failures["Compose"] = it }
        val clicks = failures.filterKeys { it.startsWith("View") }
        // Feature 019: say what is not recorded, then why (each distinct cause once).
        fun lost(keys: Map<String, String>): String = keys.entries.groupBy { (k, _) ->
            when {
                k.startsWith("View") -> "clicks on Views are not recorded"
                k == "Compose" -> "clicks on composables are not recorded"
                k == "Touch" -> "touches without a recorded handler are not recorded"
                else -> "back presses are not recorded"
            }
        }.entries.joinToString("; ") { (what, causes) -> "$what: " + causes.map { it.value }.distinct().joinToString("; ") }
        val secure = touches?.correlator?.touchesSecure ?: 0
        return when {
            clicks.isNotEmpty() -> SourceStatus(Sources.INPUT, SourceState.OFF, lost(failures), touchesSecure = secure)
            failures.isNotEmpty() -> SourceStatus(Sources.INPUT, SourceState.DEGRADED, lost(failures), detail(), touchesSecure = secure)
            else -> SourceStatus(Sources.INPUT, SourceState.ON, detail = detail(), touchesSecure = secure)
        }
    }

    /** Back scopes opened by this recorder, so a nested back (activity → dispatcher) closes once. */
    private val backOpened = ArrayList<Boolean>()

    private fun clicked(view: View) {
        val window = runCatching { view.rootView.layoutParams as? WindowManager.LayoutParams }.getOrNull()
        val secure = window != null && (window.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0
        val name = runCatching { if (view.id != View.NO_ID) view.resources.getResourceEntryName(view.id) else null }.getOrNull()
        val target = InputEvents.Target(
            name = name,
            className = view.javaClass.simpleName.ifEmpty { view.javaClass.name },
            text = (view as? TextView)?.text?.toString() ?: view.contentDescription?.toString(),
            role = if (view.isClickable) "button" else null,
            secure = secure,
            windowId = runCatching { windowIdOf(view.rootView) }.getOrNull(),
        )
        val mono = SystemClock.uptimeMillis()
        val event = buffer.append { id, seq -> InputEvents.click(id, seq, mono, System.currentTimeMillis(), target, via = "view") }
        scope.enter(event.id, Kinds.CLICK)
        touches?.correlator?.clicked(target.windowId, mono)
    }

    private fun back(via: String) {
        if (!InputEvents.recordBack(scope.currentKind())) {
            backOpened += false
            return
        }
        val event = buffer.append { id, seq -> InputEvents.back(id, seq, SystemClock.uptimeMillis(), System.currentTimeMillis(), via) }
        scope.enter(event.id, Kinds.BACK)
        backOpened += true
    }

    private fun closeBack() {
        if (backOpened.removeLastOrNull() == true) scope.exit()
    }

    private fun hook(name: String, result: Hooks.Install) {
        when (result) {
            is Hooks.Install.Installed -> Unit
            else -> failures[name] = result.describe()
        }
    }

    private inline fun guard(block: () -> Unit) {
        try {
            block()
        } catch (_: Throwable) {
        }
    }

    private companion object {
        const val DISPATCHER = "androidx.activity.OnBackPressedDispatcher"
        const val NAVIGATION_EVENT_INPUT = "androidx.navigationevent.NavigationEventInput"
        const val DETAIL = "clicks on Views and composables, and back; work moved to another thread is not linked exactly unless the app declares it"
    }
}
