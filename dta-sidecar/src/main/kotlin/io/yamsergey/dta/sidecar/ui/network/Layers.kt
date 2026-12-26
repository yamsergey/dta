package io.yamsergey.dta.sidecar.ui.network

/**
 * Which of the Network section's layers are to be seen: [screen] is the list with the entry's detail, under the rules screen;
 * [list] is the list alone, under the detail on a phone.
 */
internal class Layers(val screen: Boolean, val list: Boolean) {
    companion object {
        fun of(rules: Boolean, detail: Boolean, twoPane: Boolean) = Layers(screen = !rules, list = if (twoPane) true else !detail && !rules)
    }
}
