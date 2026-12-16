package io.yamsergey.dta.studio.timeline

/** D-309: what an empty Sequence says. An error already said above it (the note line: the tab's or the sequence's) adds nothing beneath, so nothing is added beneath. */
object SequenceEmptyText {
    fun of(app: String?, pageTotal: Int?, startMs: Long?, errorSaid: Boolean): String = when {
        errorSaid -> ""
        app == null -> "Choose an app with DTA inside."
        pageTotal != null && pageTotal > 0 -> "Nothing matches this filter."
        startMs != null -> "Nothing since the view started."
        else -> "Nothing recorded yet: use the app."
    }
}
