package io.yamsergey.dta.protocol.network

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Who made a script (protocol 4): a person or agent (`user`), or the sidecar's rule editor (`rule`). */
@Serializable
enum class ScriptOrigin {
    @SerialName("user") USER,
    @SerialName("rule") RULE,
}

/** One script of the list: result of `network_script_set`, `_enable` and `_status`, element of `network_script_list`. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class ScriptInfo(
    /** Stable random id (12 hex), assigned on first set. */
    val id: String,
    val name: String,
    @EncodeDefault val origin: ScriptOrigin = ScriptOrigin.USER,
    /** Disabled scripts stay listed and persisted and do not run. */
    @EncodeDefault val enabled: Boolean = true,
    @EncodeDefault val installedAtMs: Long = 0,
    /** False when the script will not survive a restart. */
    @EncodeDefault val persisted: Boolean = false,
    val handlers: List<ScriptHandler> = emptyList(),
    /** Counters of this process run, per script. "Hits" = [changes]. */
    @EncodeDefault val invocations: Long = 0,
    @EncodeDefault val changes: Long = 0,
    @EncodeDefault val errors: Long = 0,
    /** Why the script cannot apply. */
    val unavailable: String? = null,
    /** Libraries in the app whose traffic the script cannot reach, one statement each (an enabled script only). */
    val notApplied: List<String> = emptyList(),
    /** `network_script_status` only. */
    val source: String? = null,
)

/** Result of `network_script_list`: the scripts in the order they run, and that order as ids. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class ScriptList(@EncodeDefault val scripts: List<ScriptInfo> = emptyList(), @EncodeDefault val order: List<String> = emptyList())

/** Event `network.script.changed`, pushed to every session after any change to the list. */
@Serializable
data class ScriptsChanged(val scripts: List<ScriptInfo> = emptyList())

object ScriptEvents {
    const val CHANGED = "network.script.changed"
}

@Serializable
enum class ScriptLogLevel {
    @SerialName("log") LOG,
    @SerialName("error") ERROR,
}

@Serializable
data class ScriptLogLine(
    /** Monotonic within a process run. */
    val seq: Long,
    val timeMs: Long,
    val level: ScriptLogLevel,
    val handler: ScriptHandler? = null,
    val entryId: String? = null,
    val message: String,
    /** The script that wrote the line (protocol 4); null for lines of the runtime itself. */
    val scriptId: String? = null,
)

/** Result of `network_script_logs`. */
@Serializable
data class ScriptLogPage(
    val lines: List<ScriptLogLine>,
    /** Pass as `since` to get the following lines. */
    val next: Long,
    /** Lines lost to the ring buffer since `since`. */
    val skipped: Long = 0,
)

/** The `script` field of the `network` capability: the scripts listed, the enabled ones that apply, and one sentence per script that cannot apply. */
@Serializable
data class ScriptSummary(
    val count: Int,
    val enabled: Int,
    /** Ids of the enabled scripts that apply. */
    val ids: List<String> = emptyList(),
    val unavailable: List<String> = emptyList(),
)

/** Result of `network_script_remove`. */
@Serializable
data class ScriptRemoveResult(val removed: Boolean)

/** Result of `network_script_clear`: how many scripts were removed (all, or all of one origin). */
@Serializable
data class ScriptClearResult(val removed: Int)
