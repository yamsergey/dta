package io.yamsergey.dta.mcp

import io.yamsergey.dta.client.DaemonCallException
import io.yamsergey.dta.client.DaemonGoneException
import io.yamsergey.dta.protocol.ops.Catalog
import io.yamsergey.dta.protocol.ops.ClientErrorCodes
import io.yamsergey.dta.protocol.ops.OperationSpec
import io.yamsergey.dta.protocol.ops.Selected
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.protocol.rpc.ErrorCodes
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File

/** What a tool call returns: text, whether it is an error, and images (the layout's screen, feature 014). */
data class ToolOutcome(val text: String, val isError: Boolean, val images: List<ToolImage> = emptyList())

/**
 * DTA's agent tools (feature 008 US2): one per catalog operation offered to agents, with the
 * catalog's description and input schema. Calls go to the daemon through [call]; results are
 * the same `Selected` JSON `dta … --json` prints, bounded by [bound]; errors name the next step.
 */
class McpTools(
    private val call: suspend (operation: String, params: JsonObject) -> Selected,
    private val bound: ResultBound = ResultBound(),
    /** 077 A3: the counter `daemon.status` reports as `boundHits` (this server's own cuts). */
    private val hits: BoundHits = BoundHits.shared,
    /** D-179: where a body too large for the answer is written, for the agent to read: the DTA home's scratch, never java.io.tmpdir. */
    private val scratch: io.yamsergey.dta.client.DtaScratch = io.yamsergey.dta.client.DtaHome.resolve().scratch,
    /** Set when the daemon cannot be used at all (version conflict, old Java): every call answers it. */
    private val unusable: () -> String? = { null },
    /** The project folder whose .proto files a binary body may need (the stdio server's working folder, feature 013). */
    private val schemaFolder: java.io.File? = null,
    /** Feature 071: `network.search` streamed, with how many were found so far; null: as a plain call. */
    private val find: (suspend (params: JsonObject, progress: (Int) -> Unit) -> Selected)? = null,
) {
    @Volatile
    private var schemasSynced = false
    val tools: List<OperationSpec> = Catalog.agentTools

    fun byTool(name: String): OperationSpec? = tools.firstOrNull { it.toolName == name }

    /**
     * Runs one tool; [session] is the MCP session (null for the stdio server's one client). The
     * answer ends with what the app did since that session's previous call (features 015/016).
     */
    suspend fun invoke(toolName: String, arguments: JsonObject, session: String? = null, progress: (Int) -> Unit = {}): ToolOutcome {
        unusable()?.let { return ToolOutcome(it, isError = true) }
        val spec = byTool(toolName) ?: return ToolOutcome("Unknown tool '$toolName'. Tools: ${tools.joinToString(", ") { it.toolName }}", true)
        val outcome = runTool(spec, forSession(arguments, session), progress)
        if (spec.name == TimelineSummary.OPERATION) return outcome.toolOutcome
        val line = summary.after(session, outcome.selection ?: selectionOf(arguments))
        return if (line == null) outcome.toolOutcome else outcome.toolOutcome.copy(text = outcome.toolOutcome.text + "\n\n" + line)
    }

    /**
     * 072 FR-004 (D-113): the answer's `redaction` also carries the contract's text statement, inside the JSON (an agent
     * reads the one text; a block of its own would break clients that parse the answer).
     */
    /**
     * D-268 (077 FR-008 as amended by D-237): the gathered page of a streamed search does not pass through the daemon's dispatcher, so
     * it is fitted here like a plain page: the leading entries within the budget, omitted items with the cursor (`before`) and how.
     */
    private fun fitted(operation: String, arguments: JsonObject, answer: Selected): Selected {
        val page = answer.result as? JsonObject ?: return answer
        val detailed = (arguments["form"] as? JsonPrimitive)?.content == io.yamsergey.dta.protocol.answers.AnswerForm.DETAILED
        val budget = if (detailed) io.yamsergey.dta.protocol.answers.AnswerFit.BOUND_BUDGET else io.yamsergey.dta.protocol.answers.AnswerFit.BUDGET
        return answer.copy(result = io.yamsergey.dta.protocol.answers.AnswerFit.fit(operation, page, io.yamsergey.dta.protocol.answers.AnswerFit.networkPage(), budget))
    }

    private fun withStatement(result: kotlinx.serialization.json.JsonElement): kotlinx.serialization.json.JsonElement {
        val answer = result as? JsonObject ?: return result
        val said = answer["redaction"] as? JsonObject ?: return result
        val statement = io.yamsergey.dta.present.Statements.forRedaction(said).firstOrNull()?.detail ?: return result
        return JsonObject(answer + ("redaction" to JsonObject(said + ("statement" to JsonPrimitive(statement)))))
    }

    /** 077 A3: `daemon.status` also says how often this server's bound cut an answer, per operation (an empty map when never). */
    private fun withBoundHits(operation: String, result: kotlinx.serialization.json.JsonElement): kotlinx.serialization.json.JsonElement {
        if (operation != "daemon.status") return result
        val answer = result as? JsonObject ?: return result
        return JsonObject(answer + ("boundHits" to JsonObject(hits.counts().mapValues { JsonPrimitive(it.value) })))
    }

    /**
     * 077 A4: an HTTP session's calls say which agent they are for (a hidden field the daemon takes off before dispatch), since one
     * daemon connection carries every session. The field is ours: an agent cannot name another session's.
     */
    private fun forSession(arguments: JsonObject, session: String?): JsonObject {
        val own = JsonObject(arguments - io.yamsergey.dta.protocol.ops.RequestFields.AGENT_SESSION)
        return if (session == null) own else JsonObject(own + (io.yamsergey.dta.protocol.ops.RequestFields.AGENT_SESSION to JsonPrimitive(session)))
    }

    private class Ran(val toolOutcome: ToolOutcome, val selection: Pair<String?, String?>? = null)

    private val summary = TimelineSummary(call)

    private fun selectionOf(arguments: JsonObject): Pair<String?, String?>? {
        val device = (arguments["device"] as? JsonPrimitive)?.content
        val app = (arguments["app"] as? JsonPrimitive)?.content
        return if (device == null && app == null) null else device to app
    }

    private suspend fun runTool(spec: OperationSpec, arguments: JsonObject, progress: (Int) -> Unit): Ran {
        var selected: Selected? = null
        val outcome = try {
            val streamed = find?.takeIf { spec.name == "network.search" && arguments["output"] == null } // 077 D-231: a file target is the plain call, written whole
            val (result, image) = (if (streamed != null) fitted(spec.name, arguments, streamed(arguments, progress)) else call(spec.name, arguments)).let { s ->
                selected = s
                if (spec.name == "layout.tree") ScreenImageBound.split(s.result).let { (r, i) -> s.copy(result = r) to i } else s to null
            }
            if (spec.name == TimelineSummary.OPERATION) summary.read(arguments, result.result)
            val answer = result.copy(result = withBoundHits(spec.name, withStatement(result.result)))
            // D-282: a body too large for the answer is rewritten to a file; that is not a cut, so no bound hit is recorded for it.
            if (spec.name == "network.body" && arguments["output"] == null && !bound.fits(answer)) {
                // A body too large for the response goes to a file instead (contract mcp.md).
                val file = scratch.file(BODY_USE, "dta-body-", ".bin")
                val written = call(spec.name, JsonObject(arguments + ("output" to JsonPrimitive(file.absolutePath))))
                ToolOutcome(bound.apply(spec.name, written), isError = false)
            } else {
                ToolOutcome(bound.apply(spec.name, answer), isError = false, images = listOfNotNull(image))
            }
        } catch (e: DaemonCallException) {
            ToolOutcome(errorText(spec, e) + (autoSync(spec, arguments, e)?.let { "\n$it" } ?: ""), isError = true)
        } catch (e: DaemonGoneException) {
            ToolOutcome("${e.reason}. Call the tool again to reconnect.", isError = true)
        }
        return Ran(outcome, selected?.selection?.let { it.device to it.app })
    }

    /**
     * A binary body without a schema: the project's .proto files are synced once per session
     * (research R5), and the answer says which message types still need a mapping from the code.
     */
    private suspend fun autoSync(spec: OperationSpec, arguments: JsonObject, e: DaemonCallException): String? {
        val folder = schemaFolder ?: return null
        if (spec.name != "network.body" || schemasSynced || "protobuf schema" !in (e.message ?: "")) return null
        schemasSynced = true
        val params = buildJsonObject {
            put("folder", folder.path)
            arguments["device"]?.let { put("device", it) }
            arguments["app"]?.let { put("app", it) }
        }
        return try {
            val result = call("network.schema.sync", params).result.jsonObject
            val set = result["set"] as? JsonObject ?: return "Looked for .proto files in ${folder.path}: none compiled."
            val types = (result["unmappedTypes"] as? JsonArray)?.joinToString(", ") { (it as JsonPrimitive).content }.orEmpty()
            "DTA synced the .proto files of ${folder.path} as schema set '${(set["name"] as JsonPrimitive).content}'. " +
                "Find the endpoint that sends or returns this body in the code and map it with network_mapping_add" +
                (if (types.isNotEmpty()) " (message types: $types)" else "") + ", then fetch the body again."
        } catch (sync: DaemonCallException) {
            "Looked for .proto files in ${folder.path}: ${sync.message}"
        }
    }

    private fun errorText(spec: OperationSpec, e: DaemonCallException): String {
        val data = e.data
        val next = when (e.code) {
            ErrorCodes.INVALID_PARAMS -> "Valid parameters for ${spec.toolName}: " + spec.params.joinToString("; ") { p ->
                p.name + (if (p.enumValues.isNotEmpty()) " (${p.enumValues.joinToString("|")})" else "") + if (p.required) " required" else ""
            }
            ClientErrorCodes.SEVERAL_DEVICES -> "Pass device: one of ${(data?.get("devices") as? JsonArray)?.joinToString(", ") { (it as JsonPrimitive).content }}."
            ClientErrorCodes.NO_APP -> "Pass app with a package that has DTA inside" +
                ((data?.get("appsWithDta") as? JsonArray)?.takeIf { it.isNotEmpty() }?.let { ": ${it.joinToString(", ") { a -> (a as JsonPrimitive).content }}" } ?: ", or build the app with DTA and start it") + "."
            ClientErrorCodes.NO_DEVICE -> "Start an emulator or connect a device with USB debugging, then call again."
            else -> null
        }
        return listOfNotNull(e.message, next).joinToString("\n")
    }

    companion object {
        /** The scratch folder of the body files an agent is pointed at (`<home>/tmp/mcp-bodies`). */
        const val BODY_USE = "mcp-bodies"

        /** Tool arguments as the catalog's JSON params. */
        fun arguments(map: Map<String, Any?>?, toJson: (Any) -> String): JsonObject =
            if (map.isNullOrEmpty()) JsonObject(emptyMap()) else DtaJson.parseToJsonElement(toJson(map)).jsonObject

        val INSTRUCTIONS = """
            DTA inspects a running Android app built with DTA inside: its screen as a tree of Views and Compose nodes (layout_tree), and its network traffic — HTTP and WebSocket in one list (network_list, network_entry, network_body), with scripts that change traffic and protobuf decoding.
            When the developer points at the screen ("this", "the selected"), read layout_selection: what they selected in the IDE's Layout tab; layout_select shows them what you mean.
            Device and app may be omitted: one connected device and the foreground app are chosen, and the result's selection says so.
            Results state how values were obtained: fallback captures, degraded markers, incomplete bodies, script interventions. Read them before drawing conclusions.
            To follow traffic over time, call network_list with sinceMs set to the time of your previous call.
            To find where a value appeared in traffic, use network_search with words (q); network_list takes the same query line (filters like status:4xx host:x body:text body:/"id":\s*\d+/ dir:received type:order.update, -key:value to leave out).
            Network answers cover the app's current run (since its process last started); the answer's scope says how much more this computer keeps. Pass archive: true to include earlier runs and archived history. network_search streams with progress and stops when you cancel it; no time limit cuts it.
            Network scripts (network_script_set) change traffic inside the app: read the resource dta://network/script-api for the full API and recipes before writing one, then check network_script_status and network_script_logs — a handler that fails leaves traffic unchanged and says so only there.
            WebSocket text messages carry an envelope (format, kind, id, topic, payload); for an app's own protocol, try a rule with network_format_test and keep it with network_format_add.
        """.trimIndent()
    }
}
