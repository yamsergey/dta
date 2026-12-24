package io.yamsergey.dta.studio.timeline

/** Feature 080: the words of the Timeline tab while the switch is off, of the wait after Turn On, and of the Settings comment. */
object TimelineOffText {
    const val TITLE = "Timeline is off"
    const val WHAT = "It puts the app's taps, screens, requests and ViewModel changes on one time axis, with what caused what."
    const val BUTTON = "Turn On"
    const val COST = "Off by default: it adds a little work to the app on every tap."
    const val OFF_AGAIN = "Off again in Settings › Tools › DTA. In the terminal: "
    const val COMMAND = "dta timeline enabled on"

    const val WAITING_TITLE = "Timeline is on. Nothing recorded yet"
    const val WAITING_HINT = "Use the app: taps, screens and requests show here as they happen."

    const val SETTINGS_COMMENT = "Off: the Timeline tab shows how to turn it on and the app records nothing for it. On: recording starts now and at every start of the app; turning it off stops recording from the app's next start."

    fun recording(connected: Boolean) =
        if (connected) "Recording starts now and at every start of the app." else "Recording starts when an app with DTA connects, and at every start of the app."

    /**
     * The switch is on and nothing is recorded: no app chosen yet (it records from when one connects), or an app whose read is done and
     * holds nothing, with no filter or error to explain an empty list.
     */
    fun waiting(app: String?, pageTotal: Int?, events: Int, query: String, startMs: Long?, loading: Boolean, error: Boolean): Boolean =
        !error && (app == null || (pageTotal == 0 && events == 0 && query.isBlank() && startMs == null && !loading))
}
