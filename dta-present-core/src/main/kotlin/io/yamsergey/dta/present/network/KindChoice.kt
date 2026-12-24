package io.yamsergey.dta.present.network

/** The view's kind switch: one `kinds` filter value each. */
enum class KindChoice(val label: String, val kinds: List<String>) {
    ALL("All", emptyList()),
    HTTP("HTTP", listOf("http")),
    WEBSOCKET("WebSocket", listOf("ws-connection", "ws-message")),
}
