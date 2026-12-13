package io.yamsergey.dta.cli.format

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Feature 054: a call site names its package; an unknown one is marked. */
class LayoutCallSiteFormatTest {
    private val f = Formatters(Style.PLAIN)

    @Test
    fun `call sites show their package, unknown ones a question mark`() {
        val capture = """{"screen":{"widthPx":100,"heightPx":100},"source":"sidekick","windows":[{"type":"application","zOrder":0,"root":
            {"type":"compose","id":1,"bounds":{"left":0,"top":0,"right":10,"bottom":10},"name":"Text","text":"Hi","sourceFile":"Home.kt","lineNumber":18,"packageName":"io.example.ui","children":[
              {"type":"compose","id":2,"bounds":{"left":0,"top":0,"right":10,"bottom":10},"name":"Header","sourceFile":"h.kt","lineNumber":3,"unknownOrigin":true}]}}],
            "degraded":[{"capability":"layout","reason":"compose-call-packages-unknown: 1 calls"}]}"""
        val text = f.format("layout.tree", Json.parseToJsonElement(capture))
        assertTrue("Home.kt:18 (io.example.ui)" in text, text)
        assertTrue("h.kt:3 (?)" in text, text)
        assertTrue("compose-call-packages-unknown" in text, text)
    }

    private val box = """"bounds":{"left":0,"top":0,"right":10,"bottom":10}"""

    /** 077 FR-016: a node's chain is shown whole, rebuilt from the deltas (a base, a delta, an empty one). */
    @Test
    fun `077 - the text form shows every node's full call chain, rebuilt from the deltas`() {
        val capture = """{"screen":{"widthPx":100,"heightPx":100},"source":"sidekick","windows":[{"type":"application","zOrder":0,"root":
            {"kind":"compose","id":1,$box,"name":"Screen","callChain":[{"name":"App","sourceFile":"App.kt","lineNumber":5},{"name":"Screen","sourceFile":"Home.kt","lineNumber":10}],"chainBase":true,"children":[
              {"kind":"compose","id":2,$box,"name":"Header","callChain":[{"name":"Header","sourceFile":"h.kt","lineNumber":3}],"children":[]},
              {"kind":"compose","id":3,$box,"name":"Same","callChain":[],"children":[]}]}}]}"""
        val text = f.format("layout.tree", Json.parseToJsonElement(capture))
        assertTrue("App (App.kt:5) › Screen (Home.kt:10) › Header (h.kt:3)" in text, text)
        assertEquals(2, Regex("App \\(App.kt:5\\) › Screen \\(Home.kt:10\\)(?! ›)").findAll(text).count(), "the base and the empty delta both show the ancestor's chain: $text")
    }

    /** 077 FR-016, R4: a branch the overview does not show says how many nodes are below and the flag that opens it. */
    @Test
    fun `077 - an overview's lines say how to open a branch, and the answer's statement says what else is possible`() {
        val capture = """{"screen":{"widthPx":100,"heightPx":100},"source":"sidekick","windows":[{"type":"application","zOrder":0,"root":
            {"kind":"view","id":1,$box,"className":"android.widget.FrameLayout","childCount":2,"subtreeSize":9,"children":[
              {"kind":"view","id":4211,$box,"className":"android.widget.LinearLayout","childCount":3,"subtreeSize":6,"childrenOmitted":true,"children":[]},
              {"kind":"view","id":7,$box,"className":"android.widget.TextView","childCount":0,"subtreeSize":1,"children":[]}]}}],
            "omitted":[{"kind":"children","id":4211,"count":5}],"how":"open a node with layout.tree node=<id>; or output=<file> for the whole answer",
            "capture":{"taken":"2026-12-12T20:11:03.123Z","owner":"yours"}}"""
        val text = f.format("layout.tree", Json.parseToJsonElement(capture))
        val branch = text.lines().single { "#4211" in it }
        assertTrue("5 nodes below" in branch && "--node 4211" in branch, branch)
        assertTrue(text.lines().none { "#7" in it && "--node" in it }, "a node whose children are shown has no opening hint")
        assertTrue(text.lines().last().let { "--node" in it && "--depth" in it && "--form detailed" in it }, "the closing line names the flags: ${text.lines().last()}")
        assertTrue(Regex("""captured \d\d:\d\d:\d\d""").containsMatchIn(text), "the capture's time is shown: $text")
    }
}
