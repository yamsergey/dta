package io.yamsergey.dta.protocol.answers

import kotlin.test.Test
import kotlin.test.assertEquals

/** D-305: a statement is worded for the surface that asked, from the catalog. */
class SyntaxTest {
    @Test
    fun `an agent reads tools and name=value, the command line commands, positional arguments and flags`() {
        assertEquals("layout_tree node=<id>", Syntax.MCP.command("layout.tree", "node" to "<id>"))
        assertEquals("`dta layout --node <id>`", Syntax.CLI.command("layout.tree", "node" to "<id>"))
        // the part is positional on the command line: `dta runtime viewmodel vm1/products --offset 200`
        assertEquals("runtime_viewmodel part=vm1/products offset=200", Syntax.MCP.command("runtime.viewmodel", "part" to "vm1/products", "offset" to "200"))
        assertEquals("`dta runtime viewmodel vm1/products --offset 200`", Syntax.CLI.command("runtime.viewmodel", "part" to "vm1/products", "offset" to "200"))
        assertEquals("output=<file>", Syntax.MCP.file)
        assertEquals("--output <file>", Syntax.CLI.file)
        assertEquals("offset=2", Syntax.MCP.flag("runtime.heap.instances", "offset", "2"))
        assertEquals("--offset 2", Syntax.CLI.flag("runtime.heap.instances", "offset", "2"))
        assertEquals("`dta network list`", Syntax.CLI.op("network.list"))
        assertEquals("network.list", Syntax.MCP.op("network.list"))
    }

    @Test
    fun `the commands of a text are the backticked ones`() {
        assertEquals(listOf("dta runtime viewmodel v1 --offset 5"), Syntax.commands("read on with `dta runtime viewmodel v1 --offset 5` or --output <file>"))
    }
}
