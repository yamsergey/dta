package io.yamsergey.dta.sidecar.link

import io.yamsergey.dta.protocol.data.DataWriteResult
import io.yamsergey.dta.protocol.data.DbSchema
import io.yamsergey.dta.protocol.data.ExecResult
import io.yamsergey.dta.protocol.data.PrefType
import io.yamsergey.dta.protocol.data.PrefsContent
import io.yamsergey.dta.protocol.data.QueryPage
import io.yamsergey.dta.protocol.data.StoreList
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.protocol.rpc.RpcReply
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * The app's data as the Data screens use it (feature 081, US4): the running app's stores asked through the link (values
 * and rows are read and written through the app, which sees a change at once), or the files read while it is not
 * running ([recorded]; nothing can change then).
 */
interface DataApi {
    val recorded: Boolean

    /** Read from files because Android froze the app, not because it stopped. */
    val paused: Boolean get() = false
    val silent: Boolean get() = false

    fun list(): StoreList

    fun readPrefs(store: String): PrefsContent

    fun setPref(store: String, key: String, value: String, type: PrefType): DataWriteResult

    fun schema(store: String): DbSchema

    fun query(store: String, sql: String, offset: Int, limit: Int): QueryPage

    fun exec(store: String, sql: String): ExecResult
}

/** The running app: `data_list`, `data_prefs_read`, `data_prefs_set`, `data_db_schema`, `data_db_query`, `data_db_exec`. */
class LinkDataApi(private val call: (method: String, params: JsonObject?, timeoutMs: Long) -> RpcReply) : DataApi {
    override val recorded: Boolean get() = false

    override fun list(): StoreList = DtaJson.decodeFromJsonElement(StoreList.serializer(), call("data_list", null, CALL_MS).result)

    override fun readPrefs(store: String): PrefsContent =
        DtaJson.decodeFromJsonElement(PrefsContent.serializer(), call("data_prefs_read", buildJsonObject { put("store", store) }, CALL_MS).result)

    override fun setPref(store: String, key: String, value: String, type: PrefType): DataWriteResult =
        DtaJson.decodeFromJsonElement(DataWriteResult.serializer(), call("data_prefs_set", buildJsonObject {
            put("store", store); put("key", key); put("value", value); put("type", type.wireName)
        }, CALL_MS).result)

    override fun schema(store: String): DbSchema =
        DtaJson.decodeFromJsonElement(DbSchema.serializer(), call("data_db_schema", buildJsonObject { put("store", store) }, CALL_MS).result)

    override fun query(store: String, sql: String, offset: Int, limit: Int): QueryPage =
        DtaJson.decodeFromJsonElement(QueryPage.serializer(), call("data_db_query", buildJsonObject {
            put("store", store); put("sql", sql); put("offset", offset); put("limit", limit)
        }, CALL_MS).result)

    override fun exec(store: String, sql: String): ExecResult =
        DtaJson.decodeFromJsonElement(ExecResult.serializer(), call("data_db_exec", buildJsonObject { put("store", store); put("sql", sql) }, CALL_MS).result.jsonObject.getValue("exec"))

    private companion object {
        const val CALL_MS = 20_000L
    }
}
