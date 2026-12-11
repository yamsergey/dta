package io.yamsergey.dta.studio.network

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.ToggleAction
import io.yamsergey.dta.client.DaemonClient
import io.yamsergey.dta.protocol.network.NetworkStorageStatus
import io.yamsergey.dta.protocol.ops.Selected
import io.yamsergey.dta.protocol.rpc.DtaJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * Feature 076 (R9): "Keep on disk" is the daemon's `network.storage`, which only the plugin's own connection may
 * change. Nothing is kept here: the daemon holds it; this follows `network.storage.watch` (its first answer, then
 * each change) and calls `network.storage.set`.
 */
class NetworkStorageController(
    private val client: () -> DaemonClient?,
    private val scope: CoroutineScope,
    /** How long a call waits for the connection to be there (the page may open before the daemon connects). */
    private val waitMs: Long = 10_000,
) {
    /**
     * [status] null until the daemon has said; [watching] while the watch delivers; [error] the last failure, cleared by the
     * next success (shown in place on the settings page). [failedChange] only a change the developer asked for that failed:
     * the one thing the Network switch notifies about (no daemon while nobody clicked is not news).
     */
    data class State(
        val status: NetworkStorageStatus? = null, val watching: Boolean = false, val error: String? = null, val busy: Boolean = false,
        val failedChange: String? = null,
    )

    private val mutable = MutableStateFlow(State())
    val state: StateFlow<State> = mutable

    /** Reads the setting once (a connection that may not watch). */
    fun refresh() = scope.launch {
        val c = connection() ?: return@launch
        runCatching { c.call("network.storage").result }.fold({ show(it) }, { fail(it) })
    }

    /** Follows the daemon's watch until the returned job is cancelled; follows each new connection after the daemon went away. */
    fun follow(): kotlinx.coroutines.Job = scope.launch {
        while (true) {
            val c = connection()
            if (c == null) { kotlinx.coroutines.delay(1_000); continue }
            try {
                c.storageEvents().collect { element ->
                    val status = element["storage"] ?: element["selection"]?.let { DtaJson.decodeFromJsonElement(Selected.serializer(), it).result }
                    if (status != null) show(status, watching = true)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                mutable.value = mutable.value.copy(watching = false, error = e.message ?: e.javaClass.simpleName)
            }
            mutable.value = mutable.value.copy(watching = false)
            kotlinx.coroutines.delay(1_000)
        }
    }

    /** Turns "Keep on disk" on or off. A move may take seconds: [State.busy] says so; a refusal or a failed move is [State.error]. */
    fun set(on: Boolean) = scope.launch {
        val c = connection() ?: run { mutable.value = mutable.value.copy(failedChange = mutable.value.error); return@launch }
        mutable.value = mutable.value.copy(busy = true)
        runCatching { c.call("network.storage.set", JsonObject(mapOf("keepOnDisk" to JsonPrimitive(on)))).result }
            .fold({ show(it) }, { fail(it); mutable.value = mutable.value.copy(failedChange = mutable.value.error) })
    }

    /**
     * Feature 076 (R9): "Delete history on disk…" is the archive delete of 066 FR-010 with scope everything: every
     * closed epoch on disk (`store: disk`: the session store is not touched; the live one is never deleted). [confirm] false says only what it would remove.
     */
    suspend fun deleteAll(confirm: Boolean): io.yamsergey.dta.protocol.network.ArchiveDeleted? {
        val c = connection() ?: return null
        return runCatching {
            val result = c.call("archive.delete", JsonObject(mapOf("closedBeforeMs" to JsonPrimitive(Long.MAX_VALUE), "store" to JsonPrimitive("disk"), "confirm" to JsonPrimitive(confirm)))).result
            DtaJson.decodeFromJsonElement(io.yamsergey.dta.protocol.network.ArchiveDeletion.serializer(), result).removed
        }.onFailure { fail(it) }.getOrNull().also { if (confirm && it != null) c.call("network.storage").result.let(::show) }
    }

    /** The error shown is taken: the next change starts clean. */
    fun clearError() { mutable.value = mutable.value.copy(error = null, failedChange = null) }

    private suspend fun connection(): DaemonClient? {
        var c = client()
        val until = System.currentTimeMillis() + waitMs
        while (c == null && System.currentTimeMillis() < until) { kotlinx.coroutines.delay(200); c = client() }
        if (c == null) mutable.value = mutable.value.copy(busy = false, error = "No DTA daemon connected: where history is kept is read and changed there.")
        return c
    }

    private fun show(result: JsonElement, watching: Boolean = mutable.value.watching) {
        val status = DtaJson.decodeFromJsonElement(NetworkStorageStatus.serializer(), JsonObject(result.jsonObject.filterKeys { it != "subscription" }))
        mutable.value = State(status = status, watching = watching)
    }

    private fun fail(e: Throwable) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        mutable.value = mutable.value.copy(busy = false, error = e.message ?: e.javaClass.simpleName)
    }
}

/** The Network tab's side-toolbar switch (mockup 076, board 1): shown on while history is kept on disk. */
class KeepOnDiskToggle(
    private val controller: NetworkStorageController,
    /** Tells the developer a change failed (a notification in the IDE). */
    private val report: (String) -> Unit,
) : ToggleAction(TEXT, TOOLTIP, AllIcons.Actions.MenuSaveall) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT
    override fun isSelected(e: AnActionEvent) = controller.state.value.status?.keepOnDisk == true
    override fun setSelected(e: AnActionEvent, state: Boolean) {
        controller.clearError()
        controller.set(state)
    }

    override fun update(e: AnActionEvent) {
        super.update(e)
        val s = controller.state.value
        e.presentation.isEnabled = s.watching && !s.busy
        e.presentation.description = TOOLTIP
        reportFailedChange()
    }

    /** Notifies once about a change the developer asked for that failed; background failures (no daemon yet) stay quiet. */
    fun reportFailedChange() {
        controller.state.value.failedChange?.let { report(it); controller.clearError() }
    }

    companion object {
        const val TEXT = "Keep on disk"
        const val TOOLTIP = "Keep on disk: also save this history in the DTA home, so it survives DTA restarts. Off: kept only while DTA runs."
    }
}
