package io.yamsergey.dta.present.data

/** D-292: why a page could not be read, in the words of the row: a slow app is a timeout, a lost connection is one. */
object ReadReasons {
    fun timeout(seconds: Long): String = "?"
    fun of(message: String?, seconds: Long): String = message ?: "?"
}
