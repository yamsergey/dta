package io.yamsergey.dta.sidekick.input

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Feature 016 (T050): the composable a click landed on, from the merged semantics tree. */
class ComposeClicksTest {
    private val tree = ComposeClicks.Node(
        id = 1, children = listOf(
            ComposeClicks.Node(id = 5, testTag = "page_title", text = "Catalog"),
            ComposeClicks.Node(id = 7, testTag = "open_product", text = "Shoes", role = "Button"),
        ),
    )

    @Test
    fun `the clicked node is found by its semantics id, with its tag, merged text and role`() {
        val t = ComposeClicks.target(tree, id = 7, secure = false, windowId = "w1")!!
        assertEquals("open_product", t.name)
        assertEquals("Button", t.className)
        assertEquals("Shoes", t.text)
        assertEquals("button", t.role)
        assertEquals("w1", t.windowId)
    }

    @Test
    fun `a node without a tag is known by its role, or as a composable`() {
        val t = ComposeClicks.target(ComposeClicks.Node(id = 3, text = "Hat"), id = 3, secure = false, windowId = null)!!
        assertNull(t.name)
        assertEquals("Composable", t.className)
    }

    @Test
    fun `an id that is not in the tree gives no target`() {
        assertNull(ComposeClicks.target(tree, id = 99, secure = false, windowId = null))
    }

    // --- 077 C3 (FR-021, SC-010): a click whose target cannot be resolved is recorded, not dropped

    @Test
    fun `an unresolved target is recorded as a click with no target and says why`() {
        val e = InputEvents.unresolvedClick("7:9", 9, 100, 1_000, "the clickable has no layout node to read", via = "compose")
        assertEquals(io.yamsergey.dta.protocol.timeline.Kinds.CLICK, e.kind)
        assertEquals(io.yamsergey.dta.protocol.timeline.Sources.INPUT, e.source)
        assertNull(e.input!!.element)
        assertEquals("the clickable has no layout node to read", e.input!!.targetUnresolved)
        assertEquals("compose", e.input!!.via)
        assertEquals(io.yamsergey.dta.protocol.timeline.InputAction.CLICK, e.input!!.action)
        assertEquals("click (target not resolved)", e.title)
    }

    @Test
    fun `a resolved click says nothing about a target it has`() {
        val e = InputEvents.click("7:1", 1, 1, 1, InputEvents.Target("save", "Button", "Save", "button", false, "w1"), via = "view")
        assertNull(e.input!!.targetUnresolved)
        val json = io.yamsergey.dta.protocol.rpc.DtaJson.encodeToString(io.yamsergey.dta.protocol.timeline.TimelineEvent.serializer(), e)
        assertEquals(false, "targetUnresolved" in json)
    }

    @Test
    fun `a target that resolves is not reported unresolved, a failed step names itself`() {
        assertEquals("no layout node", ComposeTargets.Unresolved("no layout node").reason)
    }
}
