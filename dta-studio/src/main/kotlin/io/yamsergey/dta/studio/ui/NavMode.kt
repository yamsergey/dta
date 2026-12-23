package io.yamsergey.dta.studio.ui

import io.yamsergey.dta.present.context.Connection
import io.yamsergey.dta.present.context.ContextState
import io.yamsergey.dta.present.context.PausedTexts

/** Feature 075 rule 2: the width, in unscaled pixels, below which a tab's navigation becomes a combo. */
object NavMode {
    const val NARROW_BELOW = 700

    /** A window not yet laid out (width 0) is taken as wide. */
    fun narrow(width: Int): Boolean = width in 1 until NARROW_BELOW
}

/** Feature 075 rule 5: "no DTA" is the banner's statement; the tabs that need DTA show one short empty state. */
object Unavailable {
    /** What the Runtime tab reads: "No objects to read: ..." (2026-12-24). */
    const val OBJECTS = "objects to read"

    /** What the Data tab reads: "No stores to read: ...". */
    const val STORES = "stores to read"

    /** Why a tab that reads [what] ("stores to read", "objects to read") has nothing to show, or null when it has. */
    fun reason(state: ContextState, what: String, comes: String? = null): String? = when {
        state.connection == Connection.NO_DTA -> "No $what: this app has no DTA."
        // 079: an app Android paused is not an error: what the tab shows comes back when it is opened.
        state.connection == Connection.PAUSED && comes != null && state.app != null -> PausedTexts.title(comes)
        state.app == null -> "Choose an app with DTA inside."
        else -> null
    }

    /** The grey second line of the paused empty state, or null (it comes with the mascot). */
    fun hint(state: ContextState): String? = if (state.connection == Connection.PAUSED) PausedTexts.hint else null
}
