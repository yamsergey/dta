package io.yamsergey.dta.protocol.data

import io.yamsergey.dta.protocol.answers.OmittedItem
import io.yamsergey.dta.protocol.ops.ClientKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** D-270: how to read on a cut list is told in the syntax of the surface that asks, and never promises a file that is cut the same way. */
class ViewModelHowTest {
    private val cut = listOf(OmittedItem(OmittedItem.ITEMS, count = 300, next = "200", part = "vm1/products", list = "products"))

    @Test
    fun `an agent gets the tool and its parameters`() {
        val expected = "runtime_viewmodel part=vm1/products offset=200 limit=200 reads the next page of products (300 left)"
        assertEquals(expected, ViewModelHow.text(ClientKind.MCP, cut))
        assertEquals(expected, ViewModelHow.text(ClientKind.MCP_HTTP, cut))
        assertEquals(expected, ViewModelHow.text(ClientKind.IDE, cut))
    }

    @Test
    fun `the command line gets its own command and flags`() {
        assertEquals("`dta runtime viewmodel vm1/products --offset 200 --limit 200` reads the next page of products (300 left)", ViewModelHow.text(ClientKind.CLI, cut))
    }

    @Test
    fun `several cut lists are told one after the other, and no text names an output file or an internal parameter`() {
        val two = cut + OmittedItem(OmittedItem.ITEMS, count = 50, next = "200", part = "vm1/tags", list = "tags")
        for (kind in ClientKind.entries) {
            val text = ViewModelHow.text(kind, two)
            assertEquals(true, "products" in text && "tags" in text, text)
            assertFalse("output" in text, "the file is cut the same way, so it is not offered as the whole: $text")
            assertFalse(Regex("(^|[^A-Za-z0-9])_[A-Za-z]").containsMatchIn(text), text)
        }
    }
}
