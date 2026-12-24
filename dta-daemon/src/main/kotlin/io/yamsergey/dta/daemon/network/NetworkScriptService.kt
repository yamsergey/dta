package io.yamsergey.dta.daemon.network

import io.yamsergey.dta.daemon.connection.AppConnection
import io.yamsergey.dta.protocol.network.ScriptClearResult
import io.yamsergey.dta.protocol.network.ScriptInfo
import io.yamsergey.dta.protocol.network.ScriptList
import io.yamsergey.dta.protocol.network.ScriptLogPage
import io.yamsergey.dta.protocol.network.ScriptOrigin
import io.yamsergey.dta.protocol.network.ScriptRemoveResult
import io.yamsergey.dta.protocol.rpc.DtaJson
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Daemon side of the network scripts (feature 005, protocol 4: a list). */
class NetworkScriptService(private val connection: suspend () -> AppConnection) {

    suspend fun set(source: String, name: String, origin: ScriptOrigin = ScriptOrigin.USER, id: String? = null): ScriptInfo =
        DtaJson.decodeFromJsonElement(
            ScriptInfo.serializer(),
            connection().request(
                "network_script_set",
                buildJsonObject {
                    put("source", source)
                    put("name", name)
                    put("origin", if (origin == ScriptOrigin.RULE) "rule" else "user")
                    id?.let { put("id", it) }
                },
            ),
        )

    suspend fun list(): ScriptList =
        DtaJson.decodeFromJsonElement(ScriptList.serializer(), connection().request("network_script_list"))

    suspend fun status(id: String): ScriptInfo =
        DtaJson.decodeFromJsonElement(ScriptInfo.serializer(), connection().request("network_script_status", buildJsonObject { put("id", id) }))

    suspend fun enable(id: String, on: Boolean): ScriptInfo =
        DtaJson.decodeFromJsonElement(ScriptInfo.serializer(), connection().request("network_script_enable", buildJsonObject { put("id", id); put("on", on) }))

    suspend fun remove(id: String): Boolean =
        DtaJson.decodeFromJsonElement(ScriptRemoveResult.serializer(), connection().request("network_script_remove", buildJsonObject { put("id", id) })).removed

    suspend fun clear(origin: ScriptOrigin? = null): Int =
        DtaJson.decodeFromJsonElement(
            ScriptClearResult.serializer(),
            connection().request("network_script_clear", buildJsonObject { origin?.let { put("origin", if (it == ScriptOrigin.RULE) "rule" else "user") } }),
        ).removed

    /** Feature 020: a message pushed into an open connection of the app, as if the server sent it. */
    suspend fun push(connection: String?, text: String?, base64: String?, waitMs: Long?): io.yamsergey.dta.protocol.network.WsPushResult =
        DtaJson.decodeFromJsonElement(
            io.yamsergey.dta.protocol.network.WsPushResult.serializer(),
            connection().request(
                "network_ws_push",
                buildJsonObject {
                    connection?.let { put("connection", it) }
                    text?.let { put("text", it) }
                    base64?.let { put("base64", it) }
                    waitMs?.let { put("waitMs", it) }
                },
            ),
        )

    suspend fun logs(since: Long = 0, id: String? = null): ScriptLogPage =
        DtaJson.decodeFromJsonElement(
            ScriptLogPage.serializer(),
            connection().request("network_script_logs", buildJsonObject { put("since", since); id?.let { put("id", it) } }),
        )
}
