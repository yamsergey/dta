package io.yamsergey.dta.daemon.runtime

import io.yamsergey.dta.daemon.files.AnswerFile
import io.yamsergey.dta.protocol.data.ViewModelInfo
import io.yamsergey.dta.protocol.data.ViewModelList
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.protocol.rpc.InvalidParamsException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Feature 077: the shapes the daemon gives agents for the runtime reads that are large: `fields` on a listing (the id always
 * stays, R13.5), what an empty listing says, and a listing as a file (one ViewModel per line).
 */
object RuntimeAnswers {
    /** What a ViewModel in the listing can carry. */
    val VIEWMODEL_FIELDS = listOf("id", "className", "key", "owner", "properties", "savedState")

    /** [list] as the answer: only [fields] of each ViewModel when given (and its `id`), a note when nothing matched [filter]. */
    fun viewModels(list: ViewModelList, fields: List<String>?, filter: String? = null): JsonObject {
        if (fields != null) {
            val unknown = fields.filter { it !in VIEWMODEL_FIELDS }
            if (unknown.isNotEmpty()) throw InvalidParamsException("fields: ${unknown.joinToString { "'$it'" }} is not a field of a ViewModel; they are ${VIEWMODEL_FIELDS.joinToString()}")
        }
        val whole = DtaJson.encodeToJsonElement(ViewModelList.serializer(), list) as JsonObject
        val picked = if (fields == null) whole else JsonObject(whole + ("viewModels" to JsonArray(
            (whole["viewModels"] as JsonArray).map { vm -> JsonObject((vm as JsonObject).filterKeys { it == "id" || it in fields }) },
        )))
        val note = when {
            list.viewModels.isNotEmpty() || list.completeness.isNotEmpty() -> null
            filter != null -> "nothing matched '$filter' (a ViewModel whose class name contains it) among the live ViewModels; runtime.viewmodels without a filter lists them all"
            else -> "no ViewModel is alive in the app"
        }
        return if (note == null) picked else JsonObject(picked + ("note" to JsonPrimitive(note)))
    }

    /** The items of the listing as a file: one ViewModel a line. */
    fun fileItems(list: ViewModelList): Sequence<JsonElement> =
        list.viewModels.asSequence().map { DtaJson.encodeToJsonElement(ViewModelInfo.serializer(), it) }

    /** The listing written whole to [path] (or the default place) and the answer that says where. */
    fun viewModelsFile(files: AnswerFile, path: String?, header: JsonObject, list: ViewModelList, extra: JsonObject = JsonObject(emptyMap())): JsonObject {
        val target = files.writeLines(path, "runtime.viewmodels", header, fileItems(list))
        return JsonObject(buildJsonObject {
            put("file", DtaJson.encodeToJsonElement(io.yamsergey.dta.protocol.answers.FileTarget.serializer(), target))
            put("viewModels", list.viewModels.size)
        } + extra)
    }
}
