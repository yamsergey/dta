package io.yamsergey.dta.present

/**
 * A failure as recorded ("class: message") in words a person reads, the same in the CLI, the plugin and the sidecar. A
 * library's exception without a message is recorded as "class: null": the two a closed or silent server gives are said in
 * words, any other by its class alone. With a message it stays as recorded.
 */
object FailureText {
    private val WITHOUT_MESSAGE = mapOf(
        "java.io.EOFException" to "Connection closed by the server",
        "java.net.SocketTimeoutException" to "Timed out",
    )

    fun readable(recorded: String): String {
        if (!recorded.endsWith(": null")) return recorded
        val type = recorded.removeSuffix(": null")
        return WITHOUT_MESSAGE[type] ?: type
    }
}
