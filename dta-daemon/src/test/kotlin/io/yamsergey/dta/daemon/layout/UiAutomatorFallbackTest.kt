package io.yamsergey.dta.daemon.layout

import io.yamsergey.dta.protocol.layout.FallbackNode
import io.yamsergey.dta.protocol.layout.Interaction
import io.yamsergey.dta.protocol.layout.Node
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UiAutomatorFallbackTest {

    private fun parse(xml: String) = UiAutomatorFallback.parseAndPrune(xml, screenWidth = 1080, screenHeight = 2400)

    private fun Node.flatten(): List<Node> = listOf(this) + children.flatMap { it.flatten() }

    @Test
    fun `parses a real recorded launcher dump into fallback nodes`() {
        val xml = javaClass.getResource("/uiautomator/launcher.xml")!!.readText()
        val root = parse(xml)
        assertTrue(root.flatten().all { it is FallbackNode })
        assertTrue(root.flatten().isNotEmpty())
    }

    @Test
    fun `bounds are parsed from the android bracket format`() {
        val xml = wrap(
            """<node class="android.widget.TextView" text="Hello" bounds="[10,20][110,80]" clickable="false" />""",
        )
        val node = parse(xml).flatten().first { it.text == "Hello" }
        assertEquals(10, node.bounds.left)
        assertEquals(20, node.bounds.top)
        assertEquals(110, node.bounds.right)
        assertEquals(80, node.bounds.bottom)
    }

    @Test
    fun `zero-area and system-bar nodes are dropped`() {
        val xml = wrap(
            """<node class="android.view.View" text="Keep" bounds="[0,0][100,100]" />""" +
                """<node class="android.view.View" text="ZeroArea" bounds="[5,5][5,5]" />""" +
                """<node class="android.view.View" resource-id="android:id/statusBarBackground" bounds="[0,0][1080,60]" />""",
        )
        val texts = parse(xml).flatten().mapNotNull { it.text }
        assertTrue("Keep" in texts)
        assertTrue("ZeroArea" !in texts, "zero-area dropped")
        assertTrue(parse(xml).flatten().none { (it as FallbackNode).resourceId?.contains("statusBar") == true })
    }

    @Test
    fun `uninteresting single-child chain collapses`() {
        // Wrapper with no text/id/interaction and one child → child promoted.
        val xml = wrap(
            """<node class="android.widget.FrameLayout" bounds="[0,0][100,100]">""" +
                """<node class="android.widget.TextView" text="Label" bounds="[0,0][100,50]" /></node>""",
        )
        val root = parse(xml)
        // The frame wrapper should not survive as its own labeled node around one child.
        val labels = root.flatten().mapNotNull { it.text }
        assertTrue("Label" in labels)
        assertTrue(root.flatten().count { it.text == null && it.children.size == 1 } == 0)
    }

    @Test
    fun `clickable unlabeled parent fuses its single labeled leaf`() {
        val xml = wrap(
            """<node class="android.widget.LinearLayout" clickable="true" bounds="[0,0][200,80]">""" +
                """<node class="android.widget.TextView" text="Submit" clickable="false" bounds="[10,10][190,70]" /></node>""",
        )
        val fused = parse(xml).flatten().first { it.interactions.contains(Interaction.CLICKABLE) }
        assertEquals("Submit", fused.text, "label fused up onto the clickable parent")
        assertTrue(fused.children.isEmpty(), "labeled leaf consumed by fusion")
    }

    @Test
    fun `interaction and state flags map onto fallback nodes`() {
        val xml = wrap(
            """<node class="android.widget.CheckBox" text="Agree" bounds="[0,0][100,40]" """ +
                """clickable="true" checkable="true" checked="true" focusable="true" scrollable="false" />""",
        )
        val node = parse(xml).flatten().first { it.text == "Agree" } as FallbackNode
        assertTrue(Interaction.CLICKABLE in node.interactions)
        assertTrue(Interaction.FOCUSABLE in node.interactions)
        assertEquals(true, node.checked)
    }

    private fun wrap(inner: String) =
        """<?xml version='1.0'?><hierarchy rotation="0"><node class="android.widget.FrameLayout" bounds="[0,0][1080,2400]">$inner</node></hierarchy>"""

    // D-187 (002 FR-008): a failed dump never serves the file an earlier dump left behind.
    private class FakeDevice(var dumpExit: Int, val stale: String?, val fresh: String) {
        var file: String? = stale
        val calls = mutableListOf<List<String>>()
        fun run(args: List<String>): io.yamsergey.dta.daemon.adb.AdbExec.Result {
            calls += args
            val cmd = args.drop(3)
            return when {
                cmd.take(1) == listOf("rm") -> { file = null; io.yamsergey.dta.daemon.adb.AdbExec.Result(0, "", "") }
                cmd.take(2) == listOf("uiautomator", "dump") -> {
                    if (dumpExit == 0) file = fresh
                    io.yamsergey.dta.daemon.adb.AdbExec.Result(dumpExit, "", if (dumpExit == 0) "" else "Killed")
                }
                cmd.take(1) == listOf("cat") ->
                    file?.let { io.yamsergey.dta.daemon.adb.AdbExec.Result(0, it, "") }
                        ?: io.yamsergey.dta.daemon.adb.AdbExec.Result(1, "", "No such file")
                else -> io.yamsergey.dta.daemon.adb.AdbExec.Result(0, "", "")
            }
        }
    }

    private val staleXml = wrap("""<node class="android.widget.TextView" text="STALE" bounds="[0,0][100,100]" />""")
    private val freshXml = wrap("""<node class="android.widget.TextView" text="FRESH" bounds="[0,0][100,100]" />""")

    @Test
    fun `a failed dump is stated and the old file is not served`() {
        val dev = FakeDevice(dumpExit = 137, stale = staleXml, fresh = freshXml)
        val error = kotlin.runCatching { UiAutomatorFallback(dev::run, pause = {}).capture("s", 1080, 2400) }.exceptionOrNull()
        assertTrue(error != null, "capture must fail, not return a tree")
        assertTrue(error.message!!.contains("uiautomator dump failed"), error.message)
        assertTrue(error.message!!.contains("137"), error.message)
    }

    @Test
    fun `a successful dump serves the fresh file`() {
        val dev = FakeDevice(dumpExit = 0, stale = staleXml, fresh = freshXml)
        val root = UiAutomatorFallback(dev::run).capture("s", 1080, 2400)
        val texts = root.flatten().mapNotNull { it.text }
        assertTrue("FRESH" in texts && "STALE" !in texts)
    }

    // D-207 (057 US4-AS3): two dumps at once make the second die with 137 (UiAutomationService already registered).
    private class ExclusiveDevice(private val fresh: String, private val busyDumps: Int = 0) {
        val running = java.util.concurrent.atomic.AtomicInteger()
        val dumps = java.util.concurrent.atomic.AtomicInteger()
        @Volatile var overlapped = false
        fun run(cmd: List<String>): io.yamsergey.dta.daemon.adb.AdbExec.Result {
            val args = cmd.drop(2)
            return when {
                args.take(2) == listOf("shell", "uiautomator") -> {
                    val n = dumps.incrementAndGet()
                    if (running.incrementAndGet() > 1) overlapped = true
                    try {
                        Thread.sleep(60)
                        if (overlapped || n <= busyDumps) io.yamsergey.dta.daemon.adb.AdbExec.Result(137, "", "UiAutomationService already registered") else io.yamsergey.dta.daemon.adb.AdbExec.Result(0, "", "")
                    } finally { running.decrementAndGet() }
                }
                args.take(2) == listOf("shell", "cat") -> io.yamsergey.dta.daemon.adb.AdbExec.Result(0, fresh, "")
                else -> io.yamsergey.dta.daemon.adb.AdbExec.Result(0, "", "")
            }
        }
    }

    @Test
    fun `two captures at once are serialized and both succeed`() {
        val dev = ExclusiveDevice(freshXml)
        val fallback = UiAutomatorFallback(dev::run)
        val results = java.util.concurrent.ConcurrentLinkedQueue<Result<Node>>()
        val threads = List(3) { Thread { results += runCatching { fallback.capture("s", 1080, 2400) } } }
        threads.forEach { it.start() }; threads.forEach { it.join() }
        assertEquals(3, results.count { it.isSuccess }, results.mapNotNull { it.exceptionOrNull()?.message }.toString())
        assertTrue(!dev.overlapped, "no two dumps ran at the same time")
    }

    @Test
    fun `a dump that meets another uiautomator client is retried`() {
        val dev = ExclusiveDevice(freshXml, busyDumps = 2)
        val root = UiAutomatorFallback(dev::run, pause = {}).capture("s", 1080, 2400)
        assertTrue("FRESH" in root.flatten().mapNotNull { it.text })
        assertEquals(3, dev.dumps.get())
    }
}
