package io.yamsergey.dta.studio.timeline

/** D-309: what an empty Sequence says. */
object SequenceEmptyText {
    fun of(app: String?, pageTotal: Int?, startMs: Long?, sequenceError: String?): String = "Nothing recorded yet: use the app."
}
