package io.yamsergey.dta.sidecar.link

import io.yamsergey.dta.protocol.data.Access
import io.yamsergey.dta.protocol.data.DataWriteResult
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.protocol.rpc.RpcReply
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

/** `runtime_vm_set` takes its value as JSON text, as the plugin and the CLI send it: a string keeps its quotes. */
class LinkRuntimeApiTest {
    @Test
    fun `the value goes as JSON text and reads back as what was set`() {
        var sent: JsonObject? = null
        val api = LinkRuntimeApi({ _, params, _ ->
            sent = params
            RpcReply(DtaJson.encodeToJsonElement(DataWriteResult.serializer(), DataWriteResult("t", "c", Access.LIVE)))
        }, { true })
        for (value in listOf<JsonElement>(JsonPrimitive("x"), JsonPrimitive("null"), JsonPrimitive("5"), JsonPrimitive(5), JsonPrimitive(true), JsonNull)) {
            api.setProperty("vm1", "state.query", value)
            val text = sent!!.getValue("value").jsonPrimitive
            assertEquals(true, text.isString, "$value")
            // The app parses the text.
            assertEquals(value, Json.parseToJsonElement(text.content), "sent as ${text.content}")
        }
    }
}
