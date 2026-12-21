package io.yamsergey.dta.studio.ui

import com.intellij.ide.util.PropertiesComponent
import com.intellij.ui.JBSplitter

/**
 * Feature 079 (V2): a splitter that keeps a proportion for each orientation: [side] while the parts sit side by side (the list
 * wide, the detail narrow), [stacked] while one is above the other (the detail needs the room). A proportion the person sets is
 * kept under [key] (side by side) and `key.vertical` (stacked).
 */
class OrientedSplitter(private val key: String, private val side: Float, private val stacked: Float) : JBSplitter(false) {
    private var applying = false

    init {
        applying = true
        proportion = stored(false)
        applying = false
        addPropertyChangeListener(PROP_PROPORTION) { if (!applying) PropertiesComponent.getInstance().setValue(keyFor(isVertical), proportion.toString()) }
    }

    /** True while the parts are one above the other; switching puts that orientation's proportion back. */
    var vertical: Boolean
        get() = isVertical
        set(v) {
            if (v == isVertical) return
            applying = true
            try {
                orientation = v
                proportion = stored(v)
            } finally { applying = false }
        }

    private fun keyFor(vertical: Boolean) = if (vertical) "$key.vertical" else key
    private fun stored(vertical: Boolean) = PropertiesComponent.getInstance().getFloat(keyFor(vertical), if (vertical) stacked else side)
}
