package io.yamsergey.dta.daemon.network

import io.yamsergey.dta.daemon.store.OwnerOnlyFiles
import io.yamsergey.dta.protocol.rpc.DtaJson
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import java.io.File

/**
 * Feature 076 (R6): "Keep on disk", one setting for the whole daemon, in `<home>/network-storage.json`
 * (`{"keepOnDisk": false}`), owner only, written whole through a temp file. A file that cannot be
 * read means off, the default, and the log says so: never write history to disk for a damaged setting.
 */
class NetworkStorageSettings(private val home: File?, private val log: (String) -> Unit = {}) {
    @OptIn(ExperimentalSerializationApi::class)
    @Serializable
    private data class Stored(@EncodeDefault val keepOnDisk: Boolean = false)

    private val file get() = File(home!!, FILE)

    @Volatile
    var keepOnDisk: Boolean = read()
        private set

    @Synchronized
    fun set(on: Boolean) {
        if (home != null) OwnerOnlyFiles.write(file, DtaJson.encodeToString(Stored.serializer(), Stored(on)))
        keepOnDisk = on
    }

    private fun read(): Boolean {
        val f = home?.let { file }?.takeIf { it.isFile } ?: return false
        return try {
            DtaJson.decodeFromString(Stored.serializer(), f.readText()).keepOnDisk
        } catch (e: Exception) {
            log("$FILE could not be read (${e.javaClass.simpleName}); history is kept only while DTA runs (Keep on disk off)")
            false
        }
    }

    companion object {
        const val FILE = "network-storage.json"
    }
}
