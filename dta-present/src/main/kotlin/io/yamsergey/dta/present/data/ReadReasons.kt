package io.yamsergey.dta.present.data

/** D-292: why a page could not be read, in the words of the row: a slow app is a timeout, a lost connection is one. */
object ReadReasons {
    fun timeout(seconds: Long): String = "the app did not answer in $seconds s"

    /** [message] is what the call failed with (the daemon's words included); [seconds] is how long the read ran. */
    fun of(message: String?, seconds: Long): String {
        val first = message?.lineSequence()?.firstOrNull()?.takeIf { it.isNotBlank() } ?: return "the read failed"
        return if ("timed out" in first || "No response to" in first) timeout(seconds) else first
    }
}
