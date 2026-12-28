package io.yamsergey.dta.sidecar.ui

import android.view.View

/**
 * Lays out what changed inside this view now, at the size it has, instead of at the next frame: views just added are
 * there for a finger at once (D-400). For a view whose size its parent gives; before its first layout there is nothing to do.
 */
fun View.layOutNow() {
    if (width == 0 || height == 0) return
    measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
    layout(left, top, right, bottom)
}
