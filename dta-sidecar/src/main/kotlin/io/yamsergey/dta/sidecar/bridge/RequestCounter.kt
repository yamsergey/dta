package io.yamsergey.dta.sidecar.bridge

import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import io.yamsergey.dta.protocol.network.NetworkEntry
import io.yamsergey.dta.protocol.network.WsConnectionEntry
import io.yamsergey.dta.protocol.network.WsState

/**
 * The notification's numbers (feature 081): requests (HTTP calls and WebSocket connections, each once however often its entry is
 * updated), errors by the one definition of `status:error` (HTTP 4xx, 5xx or failed; a socket that failed or closed with 1006), and
 * the last request. Messages of a socket are not requests. Fed with the entries the sidekick's store writes.
 */
class RequestCounter {
    private val errorById = HashMap<String, Boolean>()
    private var errors = 0
    private var last: Notifier.Last? = null

    /** Changes with every entry taken in: the bridge posts again only when it moved. */
    @get:Synchronized var version = 0
        private set

    @Synchronized
    fun accept(entry: NetworkEntry) {
        val error: Boolean
        val line: Notifier.Last
        when (entry) {
            is HttpEntry -> {
                error = entry.state == HttpState.FAILED || (entry.status ?: 0) >= 400
                line = Notifier.Last(entry.method, target(entry.url), status(entry), entry.durationMs)
            }
            is WsConnectionEntry -> {
                error = entry.state == WsState.FAILED || entry.closeCode == 1006
                line = Notifier.Last("WS", target(entry.url), when (entry.state) { WsState.FAILED -> "failed"; WsState.CLOSED -> "closed"; WsState.OPEN -> "open"; else -> "connecting" }, null)
            }
            else -> return
        }
        val before = errorById.put(entry.id, error)
        if (error && before != true) errors++
        if (!error && before == true) errors--
        last = line
        version++
    }

    @Synchronized
    fun state(): Notifier.State = Notifier.State(errorById.size, errors, last)

    private fun status(e: HttpEntry) = when {
        e.state == HttpState.FAILED -> "failed"
        e.status != null -> e.status.toString()
        else -> "pending"
    }

    /** "/path?query" of a URL: the scheme and host are what the app says elsewhere. */
    private fun target(url: String): String {
        val afterScheme = url.substringAfter("://", url)
        val slash = afterScheme.indexOf('/')
        return if (slash < 0) "/" else afterScheme.substring(slash)
    }
}
