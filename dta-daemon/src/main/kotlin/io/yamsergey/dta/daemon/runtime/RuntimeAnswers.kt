package io.yamsergey.dta.daemon.runtime

import io.yamsergey.dta.daemon.files.AnswerFile
import io.yamsergey.dta.protocol.data.HeapInstance
import io.yamsergey.dta.protocol.data.HeapInstancesAnswer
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
    fun viewModels(list: ViewModelList, fields: List<String>?, filter: String? = null, redaction: JsonElement? = null, syntax: io.yamsergey.dta.protocol.answers.Syntax = io.yamsergey.dta.protocol.answers.Syntax.MCP): JsonObject {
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
            filter != null -> "nothing matched '$filter' (a ViewModel whose class name contains it) among the live ViewModels; ${syntax.op("runtime.viewmodels")} without a filter lists them all"
            else -> "no ViewModel is alive in the app"
        }
        val noted = if (note == null) picked else JsonObject(picked + ("note" to JsonPrimitive(note)))
        return if (redaction == null) noted else JsonObject(noted + ("redaction" to redaction))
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

    /** D-216 (FR-005): a [filter] that left no graph says so and what was searched (in the report's note, which every form carries). */
    fun diFiltered(report: io.yamsergey.dta.protocol.data.DiReport, filter: String?): io.yamsergey.dta.protocol.data.DiReport {
        if (filter == null || report.graphs.isNotEmpty()) return report
        val said = "nothing matched '$filter' (a graph's framework or name, or a binding's type, runtime type or name that contains it) among the app's dependency-injection graphs; runtime.di without a filter lists them all"
        return report.copy(note = listOfNotNull(report.note, said).joinToString("; "))
    }

    /** What an instance in the listing can carry. */
    val INSTANCE_FIELDS = listOf("id", "className", "bytes", "link", "state", "class")

    /** [answer] with only [fields] of each instance (and its `id`); when no instance matched, it says what was asked for. */
    fun heapInstances(answer: HeapInstancesAnswer, fields: List<String>?, syntax: io.yamsergey.dta.protocol.answers.Syntax = io.yamsergey.dta.protocol.answers.Syntax.MCP): JsonObject {
        if (fields != null) {
            val unknown = fields.filter { it !in INSTANCE_FIELDS }
            if (unknown.isNotEmpty()) throw InvalidParamsException("fields: ${unknown.joinToString { "'$it'" }} is not a field of an instance; they are ${INSTANCE_FIELDS.joinToString()}")
        }
        val whole = DtaJson.encodeToJsonElement(HeapInstancesAnswer.serializer(), answer) as JsonObject
        val picked = if (fields == null) whole else JsonObject(whole + ("instances" to JsonArray(
            (whole["instances"] as JsonArray).map { i -> JsonObject((i as JsonObject).filterKeys { it == "id" || it in fields }) },
        )))
        return if (answer.total > 0) picked
        else JsonObject(picked + ("matched" to JsonPrimitive("nothing matched: no live instance of ${answer.className} (exactly this class; ${syntax.flag("runtime.heap.instances", "subclasses", "true")} includes the classes that extend it)")))
    }

    /** The instances of the page written to a file, one a line. */
    fun heapInstancesFile(files: AnswerFile, path: String?, header: JsonObject, answer: HeapInstancesAnswer): JsonObject {
        val target = files.writeLines(path, "runtime.heap.instances", header, answer.instances.asSequence().map { DtaJson.encodeToJsonElement(HeapInstance.serializer(), it) })
        return buildJsonObject {
            put("file", DtaJson.encodeToJsonElement(io.yamsergey.dta.protocol.answers.FileTarget.serializer(), target))
            put("className", answer.className); put("total", answer.total); put("offset", answer.offset)
        }
    }
}
