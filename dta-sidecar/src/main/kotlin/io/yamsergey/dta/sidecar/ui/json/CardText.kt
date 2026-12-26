package io.yamsergey.dta.sidecar.ui.json

import io.yamsergey.dta.present.data.ValueSummary

/**
 * A graph card's row inside the card: a card is never wider than the layout's limit, so a long key or value is cut with "…" and the
 * ▸ / ▾ that says it opens stays. Pure, so it is tested without a device.
 */
object CardText {
    const val OPEN = " ▾"
    const val CLOSED = " ▸"

    class Row(val key: String, val value: String)

    /** [key] ("name: ") and [value] with its [arrow] in [room], as [measure] counts them. */
    fun row(key: String, value: String, arrow: String, room: Int, measure: (String) -> Int): Row {
        if (measure(key + value + arrow) <= room) return Row(key, value + arrow)
        // The key keeps up to half of the row when both are long.
        val forKey = maxOf(room / 2, room - measure(value + arrow))
        val shownKey = ValueSummary.cut(key, forKey, measure)
        return Row(shownKey, ValueSummary.cut(value, room - measure(shownKey) - measure(arrow), measure) + arrow)
    }
}
