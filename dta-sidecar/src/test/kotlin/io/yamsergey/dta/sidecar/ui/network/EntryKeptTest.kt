package io.yamsergey.dta.sidecar.ui.network

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A theme or window size change keeps where an entry's tab was scrolled to and what was open in its bodies. */
class EntryKeptTest {
    private fun read(name: String) = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/network/$name").readText()
    private val entry = read("EntryScreen.kt")
    private val body = read("BodyView.kt")
    private val network = read("NetworkScreen.kt")

    @Test
    fun `a body hands over what it read and what is open in it, and draws it without reading again`() {
        assertTrue("class Kept(val model: BodyModel, val content: BodyContent, val json: JsonViewModel.State?)" in body)
        assertTrue("restore?.let { content = it.content; render(it.content) }" in body)
        assertTrue("if (content == null)" in body.substringAfter("fun load()").substringBefore("\n\n"))
    }

    @Test
    fun `the entry keeps the scroll position and its bodies`() {
        assertTrue("class Kept(val scrollY: Int, val bodies: Map<String, BodyView.Kept>, val socket: Socket? = null)" in entry)
        assertTrue("scroll.scrollTo(0, if (row == null) y else" in entry)
    }

    @Test
    fun `the Network screen passes it to the entry built again`() {
        assertTrue("detail?.keep()" in network.substringAfter("fun keep()").substringBefore("\n"))
        assertTrue("show(page, it.tab, it.entry)" in network)
    }

    /** FR-006: a socket's messages as they were drawn, a window from the middle of its history too, survive a size change. */
    @Test
    fun `a socket is built again with what it had read, not read anew at its latest`() {
        assertTrue("class Socket(val view: EntryView, val range: IntRange, val open: Set<String>, val top: String?, val offsetDp: Float, val following: Boolean = true, val held: Boolean = false)" in entry)
        val load = entry.substringAfter("fun load(").substringBefore("private val again")
        assertTrue("restore?.socket" in load && load.indexOf("restore?.socket") < load.indexOf("EntryModel.load("), load)
        assertTrue("findViewWithTag" in entry && "item.block.tag = m.id" in java.io.File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/network/MessageList.kt").readText())
    }

    /** The header and the note count the same read: whatever replaces what was read tells both (a wider window too). */
    @Test
    fun `what was read is replaced in one place, which tells the header`() {
        val took = entry.substringAfter("private fun took(").substringBefore("\n    }")
        assertTrue("loaded = " in took && "setSubtitle(" in took, took)
        assertEquals(1, Regex("\\bloaded = ").findAll(entry).count(), "every read goes through took()")
        // A wider window arriving while the socket is read again must not end the reading.
        assertTrue("if (loaded !== v) return@runOnMain watch()" in entry)
    }
}
