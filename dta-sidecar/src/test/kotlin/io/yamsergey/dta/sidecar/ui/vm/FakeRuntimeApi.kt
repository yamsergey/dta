package io.yamsergey.dta.sidecar.ui.vm

import io.yamsergey.dta.protocol.data.Access
import io.yamsergey.dta.protocol.data.DataWriteResult
import io.yamsergey.dta.protocol.data.PropertyInfo
import io.yamsergey.dta.protocol.data.ViewModelInfo
import io.yamsergey.dta.protocol.data.ViewModelList
import io.yamsergey.dta.protocol.data.ViewModelPart
import io.yamsergey.dta.sidecar.link.RuntimeApi
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Canned answers for the ViewModel models: what the sidekick would say, no socket. */
class FakeRuntimeApi(override var running: Boolean = true) : RuntimeApi {
    override var silent = false
    var list = ViewModelList(emptyList())
    val parts = mutableMapOf<String, ViewModelPart>()
    val sets = mutableListOf<Triple<String, String, JsonElement>>()
    var reads = 0
    var failure: Exception? = null

    override fun viewModels(): ViewModelList { failure?.let { throw it }; return list }
    override fun viewModel(id: String): ViewModelPart { failure?.let { throw it }; reads++; return parts.getValue(id) }
    val pages = mutableMapOf<Pair<String, Int>, ViewModelPart>()
    override fun page(part: String, offset: Int, limit: Int): ViewModelPart { failure?.let { throw it }; return pages.getValue(part to offset) }
    override fun setProperty(viewModel: String, path: String, value: JsonElement): DataWriteResult {
        failure?.let { throw it }
        sets += Triple(viewModel, path, value)
        return DataWriteResult("viewmodel $viewModel", "$path = $value", Access.LIVE)
    }

    companion object {
        fun vm(id: String, cls: String, owner: String?, vararg props: PropertyInfo) = ViewModelInfo(id, cls, key = cls, owner = owner, properties = props.toList())
        fun prop(path: String, type: String, kind: String = "stateflow", editable: Boolean = true, value: JsonElement? = null, note: String? = null) =
            PropertyInfo(path, kind, type, value, editable, note, name = path, short = type)

        fun placesState(): JsonObject = buildJsonObject {
            put("query", "osl")
            put("searching", false)
            put("error", JsonPrimitive(null as String?))
            put("results", buildJsonArray { add(buildJsonObject { put("name", "Oslo"); put("country", "NO") }); add(buildJsonObject { put("name", "Oslo"); put("country", "US") }) })
        }

        fun placesPart(id: String = "vm1", editable: Boolean = true) = ViewModelPart(
            part = id, name = "PlacesViewModel", type = "PlacesViewModel", kind = "viewmodel", short = "PlacesViewModel (1 properties)",
            children = listOf(PropertyInfo("state", "stateflow", "PlacesState", placesState(), editable, null, name = "state", short = "PlacesState", settable = listOf("state.query", "state.searching", "state.error"))),
            className = "io.example.PlacesViewModel", owner = "back stack entry places",
        )
    }
}
