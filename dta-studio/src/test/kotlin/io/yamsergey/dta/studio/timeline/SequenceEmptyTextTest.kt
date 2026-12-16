package io.yamsergey.dta.studio.timeline

import kotlin.test.Test
import kotlin.test.assertEquals

/** D-309 (wording): with the daemon stopped the Sequence says only the daemon-stopped line, not "Nothing recorded yet" beneath it. */
class SequenceEmptyTextTest {
    @Test
    fun `an error says its line alone`() {
        assertEquals("", SequenceEmptyText.of(app = "x.y", pageTotal = null, startMs = null, errorSaid = true))
    }

    @Test
    fun `without an error the empty states read as before`() {
        assertEquals("Choose an app with DTA inside.", SequenceEmptyText.of(null, null, null, false))
        assertEquals("Nothing matches this filter.", SequenceEmptyText.of("x.y", 5, null, false))
        assertEquals("Nothing since the view started.", SequenceEmptyText.of("x.y", 0, 1L, false))
        assertEquals("Nothing recorded yet: use the app.", SequenceEmptyText.of("x.y", 0, null, false))
    }
}
