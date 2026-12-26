package io.yamsergey.dta.sidecar.settings

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/** How a JSON value is shown; the last one chosen is remembered. */
enum class JsonMode(val wire: String) {
    FORMATTED("formatted"), TREE("tree"), GRAPH("graph");

    companion object {
        fun of(wire: String?): JsonMode = entries.firstOrNull { it.wire == wire } ?: FORMATTED
    }
}

/**
 * The sidecar's few settings (data-model "Sidecar settings"), one small file under the app's `no_backup/dta/sidecar/`:
 * the notification, masking in Share, and the JSON mode last used. Written whole and renamed into place, so a crash
 * leaves the old file. The app's process changes the notification switch, the sidecar's process the rest: each change starts from
 * the file as it is, so one never undoes the other.
 */
class SidecarSettings(private val file: File) {
    @Serializable
    private data class Stored(val notificationOn: Boolean = true, val maskSecretsInShare: Boolean = false, val jsonMode: String = JsonMode.FORMATTED.wire, val savedFiltersOff: List<String> = emptyList(), val openRunPid: Int? = null)

    private var stored: Stored = read()

    var notificationOn: Boolean
        get() = stored.notificationOn
        set(value) = update { it.copy(notificationOn = value) }

    /** Share masks tokens, cookies and keys unless this is off. */
    var maskSecretsInShare: Boolean
        get() = stored.maskSecretsInShare
        set(value) = update { it.copy(maskSecretsInShare = value) }

    var jsonMode: JsonMode
        get() = JsonMode.of(stored.jsonMode)
        set(value) = update { it.copy(jsonMode = value.wire) }

    /** Saved filters from the computer that this phone has turned off (FR-014): never sent anywhere, kept apart from the synced file. */
    var savedFiltersOff: Set<String>
        get() = stored.savedFiltersOff.toSet()
        set(value) = update { it.copy(savedFiltersOff = value.toList()) }

    /** The app's run a visible sidecar screen last showed; null once the screen is left (see RunWatch). */
    var openRunPid: Int?
        get() = stored.openRunPid
        set(value) = update { it.copy(openRunPid = value) }

    private fun read(): Stored = runCatching { json.decodeFromString(Stored.serializer(), file.readText()) }.getOrDefault(Stored())

    /** Two processes write this file (the app's, for the notification; the sidecar's, for the rest): a change starts from what the file holds now. */
    @Synchronized
    private fun update(change: (Stored) -> Stored) {
        write(change(read()))
    }

    private fun write(next: Stored) {
        stored = next
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(json.encodeToString(Stored.serializer(), next))
            if (!tmp.renameTo(file)) { file.writeText(tmp.readText()); tmp.delete() }
        }
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        /** A reading of the file as it is now: the app's process asks again each time, the sidecar's process changes it. */
        fun fresh(file: File): SidecarSettings = SidecarSettings(file)

        fun of(context: Context): SidecarSettings = SidecarSettings(File(context.noBackupFilesDir, "dta/sidecar/settings.json"))
    }
}
