package io.yamsergey.dta.protocol.layout

import io.yamsergey.dta.protocol.rpc.DtaJson
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 077 B1 (R5, FR-014, FR-015, SC-004): call-chain deltas on the four recorded screens (layout/chains, with and without framework frames). */
class ChainDeltaTest {
    private val screens = listOf("weather-main", "weather-settings", "broker-list", "broker-detail")

    private fun capture(name: String): LayoutCapture {
        val text = checkNotNull(javaClass.getResource("/layout/chains/$name.json")) { "fixture $name" }.readText()
        return DtaJson.decodeFromJsonElement(LayoutCapture.serializer(), DtaJson.parseToJsonElement(text).jsonObject.getValue("result"))
    }

    private fun roots(c: LayoutCapture) = c.windows.map { it.root }

    private fun chains(roots: List<Node>): List<List<Frame>?> = roots.flatMap { it.walk().toList() }.map { (it as? ComposeNode)?.callChain }

    private fun bytes(chains: List<List<Frame>?>) = chains.sumOf { c -> c?.let { DtaJson.encodeToString(kotlinx.serialization.builtins.ListSerializer(Frame.serializer()), it).length } ?: 0 }

    @Test
    fun `every full chain is rebuilt from its deltas, on every screen with and without framework frames`() {
        for (name in screens.flatMap { listOf(it, "$it-fw") }) {
            val full = roots(capture(name))
            val rebuilt = full.map { ChainDelta.rebuild(ChainDelta.encode(it)) }
            assertTrue(chains(full).any { it != null }, "$name has chains")
            assertEquals(chains(full), chains(rebuilt), "$name: rebuilt chains equal the captured ones, node by node")
            assertEquals(full, rebuilt, "$name: the whole tree is equal after the round trip")
        }
    }

    @Test
    fun `the rebuild also works through JSON, as the plugin and the CLI read answers`() {
        val full = roots(capture("broker-detail-fw")).single()
        val encoded = DtaJson.encodeToJsonElement(Node.serializer(), ChainDelta.encode(full)).jsonObject
        val back = DtaJson.decodeFromJsonElement(Node.serializer(), ChainDelta.rebuild(encoded))
        assertEquals(full, back)
    }

    @Test
    fun `the first chain on every path is a base, the others hold only the frames they add`() {
        val encoded = roots(capture("broker-list")).map { ChainDelta.encode(it) }
        var bases = 0
        fun walk(n: Node, ancestorHasChain: Boolean) {
            val c = n as? ComposeNode
            val has = c?.callChain != null
            if (c != null && has) {
                if (ancestorHasChain) assertNull(c.chainBase, "node ${c.id}: below a chain-bearing ancestor, no base") else { assertEquals(true, c.chainBase, "node ${c.id}: first chain on its path is a base"); bases++ }
            }
            n.children.forEach { walk(it, ancestorHasChain || has) }
        }
        encoded.forEach { walk(it, false) }
        assertTrue(bases >= 1)
    }

    @Test
    fun `an opened subtree starts a base at its own root`() {
        val full = roots(capture("weather-main")).single()
        val inner = full.walk().first { it is ComposeNode && it.callChain != null && it.children.any { c -> c is ComposeNode && c.callChain != null } } as ComposeNode
        val encoded = ChainDelta.encode(inner) as ComposeNode
        assertEquals(true, encoded.chainBase)
        assertEquals(inner.callChain, encoded.callChain, "the root of the subtree carries its full chain")
        assertEquals(inner, ChainDelta.rebuild(encoded))
    }

    @Test
    fun `an empty delta means the same chain as the ancestor, no callChain means no chain`() {
        val f = listOf(Frame("A", "a.kt", 1), Frame("B", "b.kt", 2))
        fun n(id: Long, chain: List<Frame>?, vararg kids: Node) = ComposeNode(id = id, bounds = Rect(0, 0, 1, 1), callChain = chain, children = kids.toList())
        val root = n(1, f, n(2, f), n(3, null, n(4, f + Frame("C", "c.kt", 3))))
        val e = ChainDelta.encode(root)
        val kids = e.children.map { it as ComposeNode }
        assertEquals(emptyList(), kids[0].callChain, "same as the ancestor")
        assertNull(kids[1].callChain, "no chain")
        assertEquals(listOf(Frame("C", "c.kt", 3)), (kids[1].children.single() as ComposeNode).callChain, "a node under a chainless one is a delta of the nearest chain")
        assertEquals(root, ChainDelta.rebuild(e))
    }

    @Test
    fun `a chain that does not extend its ancestor's keeps a prefix of it`() {
        val a = listOf(Frame("A", "a.kt", 1), Frame("B", "b.kt", 2), Frame("C", "c.kt", 3))
        val other = listOf(Frame("A", "a.kt", 1), Frame("X", "x.kt", 9))
        fun n(id: Long, chain: List<Frame>?, vararg kids: Node) = ComposeNode(id = id, bounds = Rect(0, 0, 1, 1), callChain = chain, children = kids.toList())
        val root = n(1, a, n(2, other, n(3, other + Frame("Y", "y.kt", 1))), n(4, a))
        val e = ChainDelta.encode(root)
        val second = e.children[0] as ComposeNode
        assertEquals(1, second.chainKeep)
        assertEquals(listOf(Frame("X", "x.kt", 9)), second.callChain)
        assertNull(second.chainBase)
        val third = second.children.single() as ComposeNode
        assertNull(third.chainKeep, "this one extends its own ancestor's chain")
        assertNull((e.children[1] as ComposeNode).chainKeep)
        assertEquals(root, ChainDelta.rebuild(e))
    }

    @Test
    fun `a package filter keeps only the frames of the named packages and says so, whatever the framework frames were`() {
        val app = "io.yamsergey.dta.apps.broker"
        val withFw = ChainDelta.filter(roots(capture("broker-list-fw")).single(), listOf(app))
        val without = ChainDelta.filter(roots(capture("broker-list")).single(), listOf(app))
        assertEquals(chains(listOf(withFw)), chains(listOf(without)), "frameworkFrames does not matter with a package filter")
        val all = withFw.walk().filterIsInstance<ComposeNode>().filter { it.callChain != null }.toList()
        assertTrue(all.isNotEmpty())
        for (n in all) {
            assertEquals(true, n.chainFiltered, "node ${n.id}")
            n.callChain!!.forEach { assertTrue(it.packageName?.startsWith(app) == true, "node ${n.id}: frame ${it.name} (${it.packageName})") }
        }
        val lib = ChainDelta.filter(roots(capture("broker-list-fw")).single(), listOf("androidx.compose.material3"))
        assertTrue(lib.walk().filterIsInstance<ComposeNode>().any { n -> n.callChain.orEmpty().isNotEmpty() && n.callChain!!.all { it.packageName == "androidx.compose.material3" } }, "a library package named: its frames stay")
        assertNull((roots(capture("broker-list-fw")).single().walk().filterIsInstance<ComposeNode>().first { it.callChain != null }).chainFiltered, "an unfiltered chain says nothing")
    }

    @Test
    fun `filtered chains encode as deltas that rebuild`() {
        val filtered = ChainDelta.filter(roots(capture("broker-detail-fw")).single(), listOf("io.yamsergey.dta.apps.broker"))
        val back = ChainDelta.rebuild(ChainDelta.encode(filtered))
        assertEquals(filtered, back)
        assertNotNull(filtered.walk().filterIsInstance<ComposeNode>().firstOrNull { it.chainFiltered == true })
    }

    @Test
    fun `deltas are at least twice smaller than the full chains on every screen`() {
        for (name in screens.flatMap { listOf(it, "$it-fw") }) {
            val full = roots(capture(name))
            val deltas = full.map { ChainDelta.encode(it) }
            val f = bytes(chains(full))
            val d = bytes(chains(deltas))
            assertTrue(d * 2 <= f, "$name: deltas $d bytes, full chains $f bytes")
        }
    }
}
