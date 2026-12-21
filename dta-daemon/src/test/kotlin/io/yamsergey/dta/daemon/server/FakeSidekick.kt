package io.yamsergey.dta.daemon.server

import io.yamsergey.dta.daemon.connection.AppConnection
import io.yamsergey.dta.protocol.rpc.Event
import io.yamsergey.dta.protocol.rpc.HelloResult
import io.yamsergey.dta.protocol.rpc.PROTOCOL_VERSION
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.time.Duration

/** An app connection that answers each sidekick method from [answer] and records the requests (077: runtime and data answers). */
open class FakeSidekick(private val answer: (String, JsonObject) -> JsonElement) : AppConnection {
    override val hello = HelloResult(PROTOCOL_VERSION, "dta-sidekick", "0.1.0", "app")
    override val events: SharedFlow<Event> = MutableSharedFlow()
    override val isOpen = true
    val requests = mutableListOf<Pair<String, JsonObject>>()

    override suspend fun request(method: String, params: JsonObject?, timeout: Duration?): JsonElement {
        val p = params ?: JsonObject(emptyMap())
        requests += method to p
        return answer(method, p)
    }

    override suspend fun close() = Unit
}
