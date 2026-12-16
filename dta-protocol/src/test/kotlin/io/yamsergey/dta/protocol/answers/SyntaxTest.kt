package io.yamsergey.dta.protocol.answers

import kotlin.test.Test
import kotlin.test.assertEquals

/** D-305: statements are authored in the agent's form and said in the caller's words. */
class SyntaxTest {
    @Test
    fun `the agent's form is kept, the command line's is commands and flags`() {
        val text = "open a node with layout.tree node=<id>; call again with offset=50 to read on, or output=<file> for the whole answer"
        assertEquals(text, Syntax.MCP.words(text))
        assertEquals("open a node with dta layout --node <id>; call again with --offset 50 to read on, or --output <file> for the whole answer", Syntax.CLI.words(text))
    }

    @Test
    fun `a longer operation name is not cut by a shorter one, and words that are not parameters stay`() {
        assertEquals("dta timeline causes left out 2 nodes; use --since 5", Syntax.CLI.words("timeline.causes left out 2 nodes; use since=5"))
        assertEquals("a=b and x.y stay", Syntax.CLI.words("a=b and x.y stay"))
        assertEquals("dta runtime heap fields instance <ref>".replace("instance <ref>", "--instance <ref>"), Syntax.CLI.words("runtime.heap.fields instance=<ref>"))
    }
}
