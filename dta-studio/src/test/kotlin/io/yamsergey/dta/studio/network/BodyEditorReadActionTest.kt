package io.yamsergey.dta.studio.network

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The body editor is put into the tab from coroutines on the UI thread, which hold no read access (the IDE logs
 * "Read access is allowed from inside read-action only"); a test's own thread has it, so the source is what is checked.
 */
class BodyEditorReadActionTest {
    @Test
    fun `the editor is built inside a read action`() {
        val source = File("src/main/kotlin/io/yamsergey/dta/studio/network/BodyEditor.kt").readText()
        val body = source.substringAfter("private fun rebuild()").substringBefore("private fun release()")
        val action = body.indexOf("runReadAction")
        assertTrue(action >= 0, "rebuild takes read access")
        assertTrue(action < body.indexOf("FileDocumentManager.getInstance().getDocument"), "before the document is asked for")
    }
}
