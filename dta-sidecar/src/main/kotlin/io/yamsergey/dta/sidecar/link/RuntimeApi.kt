package io.yamsergey.dta.sidecar.link

import io.yamsergey.dta.protocol.data.DataWriteResult
import io.yamsergey.dta.protocol.data.ViewModelList
import io.yamsergey.dta.protocol.data.ViewModelPart
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.protocol.rpc.RpcReply
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * What the running app holds, as the ViewModels screens use it (feature 081, US5): read on open and on refresh only,
 * never watched. ViewModels live in the app's memory, so with no running app there is nothing to read ([running] false).
 */
interface RuntimeApi {
    val running: Boolean
    /** The app is alive and did not answer (it is not frozen by Android): it may be stalled. */
    val silent: Boolean get() = false

    /** The live ViewModels with their properties in one line each (`runtime_viewmodels`, concise). */
    fun viewModels(): ViewModelList

    /** One ViewModel with each property's value (`runtime_viewmodel`, detailed). */
    fun viewModel(id: String): ViewModelPart

    /** The next page of a list or map that [viewModel] shows cut: [limit] items of [part] from [offset]. */
    fun page(part: String, offset: Int, limit: Int): ViewModelPart

    /** Sets one value: [path] is `state.query` (`runtime_vm_set`). */
    fun setProperty(viewModel: String, path: String, value: JsonElement): DataWriteResult
}

class LinkRuntimeApi(private val call: (method: String, params: JsonObject?, timeoutMs: Long) -> RpcReply, private val isRunning: () -> Boolean, private val isSilent: () -> Boolean = { false }) : RuntimeApi {
    override val running: Boolean get() = isRunning()
    override val silent: Boolean get() = isSilent()

    override fun viewModels(): ViewModelList =
        DtaJson.decodeFromJsonElement(ViewModelList.serializer(), call("runtime_viewmodels", buildJsonObject { put("form", "concise") }, CALL_MS).result)

    override fun viewModel(id: String): ViewModelPart =
        DtaJson.decodeFromJsonElement(ViewModelPart.serializer(), call("runtime_viewmodel", buildJsonObject { put("part", id); put("form", "detailed"); put("depth", DEPTH) }, CALL_MS).result)

    override fun page(part: String, offset: Int, limit: Int): ViewModelPart = DtaJson.decodeFromJsonElement(ViewModelPart.serializer(), call("runtime_viewmodel", buildJsonObject {
        put("part", part); put("offset", offset); put("limit", limit); put("form", "detailed"); put("depth", DEPTH)
    }, CALL_MS).result)

    override fun setProperty(viewModel: String, path: String, value: JsonElement): DataWriteResult =
        DtaJson.decodeFromJsonElement(DataWriteResult.serializer(), call("runtime_vm_set", buildJsonObject {
            // The app takes the value as JSON text (as the plugin and the CLI send it): a string keeps its quotes.
            put("viewModel", viewModel); put("path", path); put("value", value.toString())
        }, CALL_MS).result)

    private companion object {
        const val CALL_MS = 20_000L
        const val DEPTH = 8
    }
}
