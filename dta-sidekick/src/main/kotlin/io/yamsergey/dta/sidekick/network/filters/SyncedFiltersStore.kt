package io.yamsergey.dta.sidekick.network.filters

import io.yamsergey.dta.protocol.network.SyncedFilters
import io.yamsergey.dta.protocol.rpc.DtaJson
import java.io.File

/**
 * Feature 081 (FR-014): the computer's saved filters as the device keeps them, one file `saved-filters.json` in
 * [dir] (the app's DTA network folder), replaced whole at each sync through a temp file and a rename. The sidecar
 * reads it with the same class while the app is not running; reading never creates anything.
 */
class SyncedFiltersStore(private val dir: File?) {
    /** What was last synced; nothing (never synced) when there is no file or it cannot be read. */
    fun read(): SyncedFilters {
        val file = dir?.let { File(it, FILE) }?.takeIf { it.isFile } ?: return SyncedFilters()
        return runCatching { DtaJson.decodeFromString(SyncedFilters.serializer(), file.readText()) }.getOrDefault(SyncedFilters())
    }

    /** Writes [filters]; throws when the folder cannot be written, so the caller says so. */
    fun write(filters: SyncedFilters) {
        val target = dir ?: error("saved filters: no folder to keep them in")
        check(target.isDirectory || target.mkdirs()) { "saved filters: cannot create ${target.name}" }
        val file = File(target, FILE)
        val tmp = File(target, "$FILE.tmp")
        tmp.writeText(DtaJson.encodeToString(SyncedFilters.serializer(), filters))
        if (!tmp.renameTo(file)) {
            file.delete()
            check(tmp.renameTo(file)) { "saved filters: cannot write $FILE" }
        }
    }

    companion object {
        const val FILE = "saved-filters.json"
    }
}
