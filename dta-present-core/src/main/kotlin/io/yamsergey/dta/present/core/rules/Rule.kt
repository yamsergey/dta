package io.yamsergey.dta.present.core.rules

/** How a rule's target is matched against a request's or connection's URL. */
enum class TargetKind(val wire: String) {
    EXACT_URL("exactUrl"),
    PATH_ANY_QUERY("pathAnyQuery"),
    HOST("host"),
}

/** What a rule applies to: [value] is a full URL (HTTP or WebSocket); [method] narrows HTTP rules. */
data class RuleTarget(val kind: TargetKind, val value: String, val method: String? = null)

enum class FailMode(val wire: String) { DROPPED("dropped"), TIMEOUT("timeout") }

/** How long a rule acts: until it is turned off, or on the next matching request (connection) only. */
enum class RuleDuration(val wire: String) {
    UNTIL_OFF("untilOff"),
    NEXT_REQUEST("nextRequest"),
}

/** The body an error rule answers when none is typed: it says what its status says. */
fun errorBody(status: Int): String {
    val words = when (status) {
        400 -> "Bad request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not found"
        408 -> "Request timeout"
        409 -> "Conflict"
        422 -> "Unprocessable content"
        429 -> "Too many requests"
        500 -> "Internal server error"
        502 -> "Bad gateway"
        503 -> "Service unavailable"
        504 -> "Gateway timeout"
        else -> "Error $status"
    }
    return "{\"error\":\"$words\"}"
}

/** What a rule does. The first six are for requests; the last three for WebSocket connections (FR-030a). */
sealed interface RuleAction {
    data class Delay(val ms: Long) : RuleAction
    data class Slow(val bytesPerSecond: Long) : RuleAction
    data class Error(
        val status: Int,
        val contentType: String = "application/json",
        val body: String = errorBody(status),
    ) : RuleAction
    data class Fail(val mode: FailMode, val ms: Long = RuleScripts.HOLD_MS) : RuleAction
    data object Offline : RuleAction
    data class DelayMessages(val ms: Long) : RuleAction
    data class PauseStream(val ms: Long) : RuleAction
    data object DropConnection : RuleAction
}

/** One rule: a [target], an [action] and a [duration]. It becomes a script of origin `rule` ([RuleScripts]). */
data class Rule(val target: RuleTarget, val action: RuleAction, val duration: RuleDuration = RuleDuration.UNTIL_OFF)
