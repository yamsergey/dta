package io.yamsergey.dta.daemon.network

import io.yamsergey.dta.daemon.connection.AppConnection
import io.yamsergey.dta.protocol.network.ScriptEvents
import io.yamsergey.dta.protocol.network.ScriptsChanged
import io.yamsergey.dta.protocol.rpc.DtaJson
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Spec 081: the app's `network.script.changed` notices while collected, over one connection after another. */
class ScriptWatch(
    private val connect: suspend () -> AppConnection,
    private val retryMs: Long = 1_000,
) {
    fun watch(): Flow<ScriptsChanged> = channelFlow {
        while (isActive) {
            val app = runCatching { connect() }.getOrNull()
            if (app != null && app.isOpen) {
                coroutineScope {
                    val forward = launch {
                        app.events.filter { it.name == ScriptEvents.CHANGED }.collect { e ->
                            e.data?.let { runCatching { DtaJson.decodeFromJsonElement(ScriptsChanged.serializer(), it) }.getOrNull() }?.let { send(it) }
                        }
                    }
                    while (app.isOpen) delay(200)
                    forward.cancel()
                }
            }
            delay(retryMs)
        }
    }
}
