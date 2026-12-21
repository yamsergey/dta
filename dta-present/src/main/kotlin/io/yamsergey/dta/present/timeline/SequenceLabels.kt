package io.yamsergey.dta.present.timeline

import io.yamsergey.dta.protocol.timeline.SequenceStep
import java.time.ZoneId

/** A step's label in parts, so the query can be coloured and cut last: [text] is their concatenation. */
data class Label(val prefix: String, val path: String, val query: String, val suffix: String) {
    val text: String get() = prefix + path + query + suffix

    /** This label cut to [room] (as [width] measures): the path from the left first, then the query's tail with `…`. */
    fun fit(room: Int, width: (String) -> Int): Label = this
}

/** Feature 079 (B2): what the Sequence's rows say, the same for the plugin and the command line. */
class SequenceLabels(private val steps: List<SequenceStep>, private val zone: ZoneId = ZoneId.systemDefault()) {
    fun label(step: SequenceStep): Label = Label(step.label, "", "", "")

    /** The lines of a step's hover. */
    fun hover(step: SequenceStep): List<String> = emptyList()
}
