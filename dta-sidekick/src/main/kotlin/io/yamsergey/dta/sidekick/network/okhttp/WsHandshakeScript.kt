package io.yamsergey.dta.sidekick.network.okhttp

import io.yamsergey.dta.sidekick.network.NetworkRecorder
import okhttp3.Call

/**
 * An OkHttp WebSocket handshake is an HTTP call: the network script sees it as a request
 * and may change it (another URL, headers). The connection entry is created before that,
 * with the app's URL. Once the handshake is through (or has failed), the connection takes what
 * the script did, as an HTTP entry shows it: the URL it actually connected to, what the app
 * asked for in `appRequest`, and what the script did in `interventions`.
 */
internal object WsHandshakeScript {

    /** `RealWebSocket.call`, the call the handshake runs as (the same in OkHttp 4 and 5); null when the field is not there. */
    fun callOf(socket: Any): Call? = runCatching {
        socket.javaClass.getDeclaredField("call").apply { isAccessible = true }.get(socket) as? Call
    }.getOrNull()

    fun apply(recorder: NetworkRecorder, contexts: CallContexts, connectionId: String, call: Call?) {
        val note = call?.let(contexts::handshake) ?: return
        recorder.wsScripted(
            connectionId,
            url = note.sentUrl?.let(OkHttpWebSocketCapture::wsUrl),
            appRequest = note.appRequest?.let { it.copy(url = OkHttpWebSocketCapture.wsUrl(it.url)) },
            records = note.records,
        )
    }
}
