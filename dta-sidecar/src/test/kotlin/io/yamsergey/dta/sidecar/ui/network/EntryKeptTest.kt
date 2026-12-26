package io.yamsergey.dta.sidecar.ui.network

import java.io.File
import kotlin.test.Test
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
        assertTrue("class Kept(val scrollY: Int, val bodies: Map<String, BodyView.Kept>)" in entry)
        assertTrue("scrollTo(0, y)" in entry)
    }

    @Test
    fun `the Network screen passes it to the entry built again`() {
        assertTrue("detail?.keep()" in network.substringAfter("fun keep()").substringBefore("\n"))
        assertTrue("show(page, it.tab, it.entry)" in network)
    }
}
