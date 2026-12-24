package io.yamsergey.dta.sidekick.network.script

import io.yamsergey.dta.protocol.network.ScriptOrigin
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.io.File

/** A persisted script: what [ScriptStore.load] returns. */
data class StoredScript(
    val id: String,
    val name: String,
    val origin: ScriptOrigin,
    val enabled: Boolean,
    val source: String,
    val installedAtMs: Long,
)

/**
 * One file per script plus an index, under `scripts/` next to the network history (app-private, removed
 * with the app's data): `<id>.js` (the source), `<id>.json` (name, origin, enabled, installedAtMs) and
 * `index.json` (`{"order":[ids]}`, the run order). Writes go to a temp file and are renamed. Never
 * throws: an unusable location just cannot persist, which the script's `persisted` states.
 */
class ScriptStore(dir: File?) {

    private val root = dir?.let { File(it, "scripts") }

    fun save(script: StoredScript): Boolean {
        val target = root ?: return false
        return try {
            if (!target.isDirectory && !target.mkdirs()) return false
            write(File(target, "${script.id}.js"), script.source)
            write(File(target, "${script.id}.json"), buildJsonObject {
                put("name", script.name)
                put("origin", if (script.origin == ScriptOrigin.RULE) "rule" else "user")
                put("enabled", script.enabled)
                put("installedAtMs", script.installedAtMs)
            }.toString())
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** Writes the run order; ids not in [order] are not loaded back. */
    fun saveOrder(order: List<String>): Boolean {
        val target = root ?: return false
        return try {
            if (!target.isDirectory && !target.mkdirs()) return false
            write(File(target, INDEX), buildJsonObject { put("order", JsonArray(order.map { JsonPrimitive(it) })) }.toString())
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** The persisted scripts in run order; a script whose files are unreadable is skipped. */
    fun load(): List<StoredScript> = try {
        val target = root?.takeIf { it.isDirectory } ?: return emptyList()
        val order = File(target, INDEX).takeIf { it.isFile }?.let { f ->
            Json.parseToJsonElement(f.readText()).jsonObject["order"]?.jsonArray?.map { it.jsonPrimitive.content }
        } ?: emptyList()
        order.mapNotNull { id -> loadOne(target, id) }
    } catch (_: Throwable) {
        emptyList()
    }

    private fun loadOne(dir: File, id: String): StoredScript? = try {
        val source = File(dir, "$id.js").takeIf { it.isFile }?.readText()
        val meta = File(dir, "$id.json").takeIf { it.isFile }?.let { Json.parseToJsonElement(it.readText()).jsonObject }
        if (source == null || meta == null) null else StoredScript(
            id = id,
            name = meta["name"]?.jsonPrimitive?.contentOrNull ?: id,
            origin = if (meta["origin"]?.jsonPrimitive?.contentOrNull == "rule") ScriptOrigin.RULE else ScriptOrigin.USER,
            enabled = meta["enabled"]?.jsonPrimitive?.boolean ?: true,
            source = source,
            installedAtMs = meta["installedAtMs"]?.jsonPrimitive?.long ?: 0,
        )
    } catch (_: Throwable) {
        null
    }

    fun remove(id: String) {
        val target = root ?: return
        try {
            File(target, "$id.js").delete()
            File(target, "$id.json").delete()
        } catch (_: Throwable) {
        }
    }

    /** Deletes every persisted script and the index. */
    fun clear() {
        val target = root ?: return
        try {
            target.listFiles()?.forEach { it.delete() }
        } catch (_: Throwable) {
        }
    }

    private fun write(file: File, text: String) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(file)) {
            file.delete()
            check(tmp.renameTo(file)) { "cannot write ${file.name}" }
        }
    }

    private companion object {
        const val INDEX = "index.json"
    }
}
