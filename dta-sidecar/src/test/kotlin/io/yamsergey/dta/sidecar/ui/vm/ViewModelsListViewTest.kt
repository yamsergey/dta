package io.yamsergey.dta.sidecar.ui.vm

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Leaving a ViewModel's state killed the sidecar ("The specified child already has a parent"): the list's column was put into a new ScrollView
 * each time the list was shown, while still a child of the previous one. The scroller is made once, and a view is added only after the frame is emptied.
 */
class ViewModelsListViewTest {
    private val source = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/vm/ViewModelsScreen.kt").readText()

    @Test
    fun `the column has one scroller, made with the screen`() {
        assertEquals(1, Regex("""addView\(column\)""").findAll(source).count())
        assertTrue("private val list = ScrollView(context).apply { addView(column) }" in source)
    }

    @Test
    fun `the frame is emptied before anything is put into it`() {
        val show = source.substringAfter("private fun show() {").substringBefore("\n    }")
        assertTrue(show.indexOf("frame.removeAllViews()") in 0 until show.indexOf("frame.addView("), show)
    }
}
