package io.yamsergey.dta.cli.format

import io.yamsergey.dta.daemon.AgentSettings
import io.yamsergey.dta.daemon.server.FakeOperations
import io.yamsergey.dta.daemon.server.FakeSidekick
import io.yamsergey.dta.daemon.server.OperationDispatcher
import io.yamsergey.dta.daemon.server.Selector
import io.yamsergey.dta.protocol.data.Access
import io.yamsergey.dta.protocol.data.PrefEntry
import io.yamsergey.dta.protocol.data.PrefType
import io.yamsergey.dta.protocol.data.PrefsContent
import io.yamsergey.dta.protocol.ops.ClientKind
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.protocol.timeline.AppPayload
import io.yamsergey.dta.protocol.timeline.TimelineEvent
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * D-305: DTA never shows data the app does not have. An app's own value with keys `how`, `note` and `decodeNote`, whose text looks like what a
 * statement says (an operation, a `name=value`), comes back byte for byte, at any depth, in the structured answer (`--json`) and in the text,
 * for every surface and every operation that carries app values.
 */
class AppDataUntouchedTest {
    private val value = """{"how":"offset=3","note":"see network.list","decodeNote":"output=<file>","inner":{"how":"offset=3","note":"see network.list","deep":{"decodeNote":"output=<file> layout.tree node=<id>"}}}"""
    private val fake = FakeOperations()
    private val sidekick = FakeSidekick { method, _ ->
        when (method) {
            "runtime_viewmodels" -> Json.parseToJsonElement("""{"viewModels":[{"id":"v1","className":"app.A","properties":[{"path":"state","name":"state","kind":"stateflow","type":"S","value":$value,"editable":true}]}]}""")
            "data_prefs_read" -> DtaJson.encodeToJsonElement(PrefsContent.serializer(), PrefsContent("prefs:settings", listOf(PrefEntry("k", PrefType.STRING, Json.parseToJsonElement(value))), Access.LIVE, "n"))
            else -> error(method)
        }
    }.also { fake.sidekick = it }
    private val dispatcher = OperationDispatcher(fake, Selector(fake::devices, fake::apps), agents = AgentSettings.inMemory(false))
    private val formatters = Formatters(Style.PLAIN)

    private val pieces = listOf(""""how":"offset=3"""", """"note":"see network.list"""", """"decodeNote":"output=<file>"""", """"decodeNote":"output=<file> layout.tree node=<id>"""")

    private fun asked(op: String, kind: ClientKind, params: JsonObject = JsonObject(emptyMap())): JsonElement = runBlocking { dispatcher.dispatch(op, params, kind).result }

    @Test
    fun `an app value with how, note and decodeNote keys is returned as it is, for every surface`() {
        fake.timelineEvents = listOf(TimelineEvent("1:1", 1, 1, 1, "app", "app/x", app = AppPayload("n", attrs = mapOf("how" to "offset=3", "note" to "see network.list", "decodeNote" to "output=<file>"))))
        for (kind in listOf(ClientKind.CLI, ClientKind.MCP, ClientKind.IDE)) {
            for ((op, params) in listOf(
                "runtime.viewmodels" to buildJsonObject { put("form", "detailed") },
                "data.prefs.read" to buildJsonObject { put("store", "prefs:settings") },
            )) {
                val result = asked(op, kind, params)
                val json = result.toString()
                for (piece in pieces.take(3)) assertTrue(piece in json, "$kind $op: `$piece` changed in the structured answer: $json")
                assertTrue(pieces[3] in json, "$kind $op: the deep value changed: $json")
                if (kind == ClientKind.CLI) {
                    val text = formatters.format(op, result)
                    assertTrue("offset=3" in text && "see network.list" in text && "output=<file>" in text, "$op: the text changed the app's value:\n$text")
                }
            }
            val events = asked("timeline.events", kind).toString()
            assertTrue(""""how":"offset=3"""" in events && """"note":"see network.list"""" in events && """"decodeNote":"output=<file>"""" in events, "$kind timeline.events: an app attribute changed: $events")
        }
    }
}
