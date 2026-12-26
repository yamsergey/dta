package io.yamsergey.dta.studio.network

import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.editor.EditorFactory
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/**
 * The editor a pane builds, on the thread the panels build it on: [BodyEditor.show] then the component added,
 * from a coroutine on [Dispatchers.Main], which holds no lock of its own. Off the test's dispatch thread,
 * which holds the write-intent lock and would hide both "no read access" and "WriteIntentReadAction from ReadAction".
 */
class BodyEditorReadActionTest : BasePlatformTestCase() {
    override fun runInDispatchThread() = false

    fun `test a body shown from a coroutine is an editor with its text`() = runBlocking {
        withContext(Dispatchers.Main) {
            val editor = BodyEditor(project)
            editor.show("{\"a\":1}", "json")
            try {
                editor.addNotify() // displayable without a window: the editor is created
                val created = EditorFactory.getInstance().allEditors.single { it.component.parent === editor }
                assertEquals("{\"a\":1}", editor.text())
                assertEquals(7, runReadAction { created.document.textLength })
                delay(500) // folding and the marks come later; an error there fails the test
                editor.show("second", "txt", editable = true)
                assertEquals("second", editor.text())
                assertEquals(1, editor.componentCount)
            } finally {
                editor.removeNotify()
            }
        }
    }
}
