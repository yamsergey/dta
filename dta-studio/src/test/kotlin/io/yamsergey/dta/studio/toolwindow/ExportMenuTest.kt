package io.yamsergey.dta.studio.toolwindow

import kotlin.test.Test
import kotlin.test.assertEquals

class ExportMenuTest {
    /** PLUGIN-006 (072 FR-013): the strip's Export HAR menu offers the masked export and, named as such, the one with secrets. */
    @Test
    fun `the Export HAR menu holds the masked export and the one with secrets, each with its hint`() {
        val choices = NetworkPanel.exportChoices {}
        assertEquals(
            listOf("Export HAR…" to "secrets masked", "Export HAR with Secrets…" to "for you only"),
            choices.map { it.templatePresentation.text to it.hint },
        )
    }
}
