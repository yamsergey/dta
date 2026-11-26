package io.yamsergey.dta.studio.ui

import io.yamsergey.dta.present.context.Connection
import io.yamsergey.dta.present.context.ContextState

/** Feature 075 rule 2: the width, in unscaled pixels, below which a tab's navigation becomes a combo. */
object NavMode {
    const val NARROW_BELOW = 700

    /** A window not yet laid out (width 0) is taken as wide. */
    fun narrow(width: Int): Boolean = width in 1 until NARROW_BELOW
}

/** Feature 075 rule 5: "no DTA" is the banner's statement; the tabs that need DTA show one short empty state. */
object Unavailable {
    /** Why a tab that reads [what] ("stores to read", "the running app") has nothing to show, or null when it has. */
    fun reason(state: ContextState, what: String): String? = when {
        state.connection == Connection.NO_DTA -> "No $what: this app has no DTA."
        state.app == null -> "Choose an app with DTA inside."
        else -> null
    }
}
