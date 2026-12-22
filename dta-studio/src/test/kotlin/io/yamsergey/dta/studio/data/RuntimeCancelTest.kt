package io.yamsergey.dta.studio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.util.concurrent.CopyOnWriteArrayList
import javax.swing.tree.DefaultMutableTreeNode

/**
 * Feature 079: a read that the next read cancelled (the app was switched) is not an answer: it neither goes on reading nor shows
 * "StandaloneCoroutine was cancelled", and the new app's read completes with its sections' children.
 */
class RuntimeCancelTest : BasePlatformTestCase() {
    private val scope = CoroutineScope(Dispatchers.Default)
    private val trail = CopyOnWriteArrayList<Pair<Int, String>>()
    private val firstRead = CompletableDeferred<Unit>()
    @Volatile private var generation = 0

    private fun answer(op: String): JsonObject = Json.parseToJsonElement(
        when (op) {
            "runtime.activities" -> """{"pid":1,"process":"app","activities":[]}"""
            "runtime.navigation" -> """{"hosts":[]}"""
            "runtime.viewmodels" -> """{"viewModels":[{"id":"v1","className":"app.CartViewModel","owner":"activity MainActivity","properties":[{"path":"state","kind":"stateflow","type":"S","value":{"items":2},"editable":true}]}]}"""
            "runtime.functions" -> """{"functions":[]}"""
            else -> error(op)
        },
    ).jsonObject

    override fun tearDown() { try { scope.cancel() } finally { super.tearDown() } }

    private fun until(what: String, check: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!check()) { check(System.currentTimeMillis() < end) { "timed out: $what" }; UIUtil.dispatchAllInvocationEvents(); Thread.sleep(20) }
    }

    fun `test a read the next one cancelled asks for nothing more and shows nothing, the new read completes`() {
        val shown = CopyOnWriteArrayList<String>()
        val p = RuntimePanel(project, scope, ui = { r -> r.run(); shown += "${p0?.statusLine}" }, now = { "10:58:12" }) { op, _ ->
            val mine = if (op == "runtime.activities") ++generation else generation
            trail += mine to op
            // The first app's first answer never comes (the app was switched meanwhile).
            if (mine == 1 && op == "runtime.activities") firstRead.await()
            answer(op)
        }
        p0 = p
        p.load()
        until("first read asks") { trail.isNotEmpty() }
        p.load()
        until("the new read finished") { (p.tree.model.root as DefaultMutableTreeNode).depthFirstEnumeration().toList().any { "${(it as DefaultMutableTreeNode).userObject}".startsWith("CartViewModel") } }
        firstRead.complete(Unit)
        Thread.sleep(300)
        UIUtil.dispatchAllInvocationEvents()
        assertEquals("the cancelled read stops where it was: ${trail.toList()}", listOf(1 to "runtime.activities"), trail.filter { it.first == 1 })
        assertTrue("the new read asked for all four: ${trail.toList()}", trail.count { it.first == 2 } == 4)
        assertTrue(shown.toString(), shown.none { it.contains("cancelled") })
        val root = p.tree.model.root as DefaultMutableTreeNode
        val viewModels = root.children().toList().map { it as DefaultMutableTreeNode }.first { "${it.userObject}".startsWith("ViewModels") }
        assertEquals(1, viewModels.childCount)
    }

    private var p0: RuntimePanel? = null

    fun `test attempt gives a failure for an error and a timeout, and lets a cancellation through`() = runBlocking {
        val failed = RuntimePanel.attempt<Int> { error("boom") }
        assertEquals("boom", failed.exceptionOrNull()?.message)
        val timedOut = RuntimePanel.attempt<Int> { withTimeout(20) { delay(10_000); 1 } }
        assertTrue(timedOut.isFailure)
        var after = false
        val job = launch(Dispatchers.Default) {
            RuntimePanel.attempt<Int> { delay(10_000); 1 }
            after = true
        }
        delay(50)
        job.cancel()
        job.join()
        assertFalse("a cancelled read does not go on", after)
        assertTrue(job.isCancelled)
        assertEquals(5, RuntimePanel.attempt { 5 }.getOrNull())
    }
}
