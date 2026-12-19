package io.yamsergey.dta.daemon.layout

import io.yamsergey.dta.protocol.layout.AlignmentKind
import io.yamsergey.dta.protocol.layout.CaptureSource
import io.yamsergey.dta.protocol.layout.DegradationCodes
import io.yamsergey.dta.protocol.layout.LayoutCapture
import io.yamsergey.dta.protocol.layout.Rect
import io.yamsergey.dta.protocol.layout.Screen
import io.yamsergey.dta.protocol.layout.ScreenImageState
import io.yamsergey.dta.protocol.layout.ScreenWindow
import io.yamsergey.dta.protocol.layout.ScreenWindowKind
import io.yamsergey.dta.protocol.layout.ViewNode
import io.yamsergey.dta.protocol.layout.Window
import io.yamsergey.dta.protocol.layout.WindowType
import kotlinx.coroutines.runBlocking
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.Base64
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Feature 014 (T006, contract "Daemon order"): the screen around the tree, every branch stated. */
class ScreenCaptureTest {
    private val pkg = "io.yamsergey.dta.fixture.channel"
    private fun res(name: String) = javaClass.getResource("/windowdump/$name.txt")!!.readText()

    private fun png(w: Int = 1080, h: Int = 2400, spot: Rect? = null): ByteArray {
        val image = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        image.createGraphics().apply {
            color = Color.WHITE; fillRect(0, 0, w, h)
            spot?.let { color = Color.RED; fillRect(it.left, it.top, it.width, it.height) }
            dispose()
        }
        return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
    }

    private val tree = LayoutCapture(
        screen = Screen(1080, 2400, 2.625f),
        source = CaptureSource.SIDEKICK,
        windows = listOf(Window(type = WindowType.APPLICATION, zOrder = 0, root = ViewNode(id = 1, bounds = Rect(0, 0, 1080, 2400), className = "DecorView"))),
    )

    /** A scripted device: each call takes the next answer; [log] records the order. */
    private inner class Device(
        windows: List<String> = listOf("portrait", "portrait"),
        private val policy: String = "policy-on",
        images: List<() -> ByteArray> = listOf({ png() }, { png() }),
    ) {
        val log: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf<String>())
        private val windows = windows.toMutableList()
        private val images = images.toMutableList()
        val capture = ScreenCapture(
            dumpsys = { _, args ->
                log += "dumpsys ${args.joinToString(" ")}"
                if (args == listOf("window", "policy")) res(policy) else res(this.windows.removeAt(0))
            },
            screencap = { _ -> log += "screencap"; this.images.removeAt(0)() },
            clock = { 1_000L },
        )

        fun run(output: String? = null, base: LayoutCapture = tree) = runBlocking {
            capture.capture("emulator-5554", pkg, output) { log += "tree"; base }
        }
    }

    private fun LayoutCapture.codes() = degraded.orEmpty().map { it.reason.substringBefore(':') }

    @Test
    fun `the order is windows, image A, tree, image B, windows - and image B is returned`() {
        val b = png(spot = Rect(0, 0, 1, 1))
        val d = Device(images = listOf({ png() }, { b }))
        val c = d.run()
        // D-149: the two dumpsys before the tree, and image B with the last dumpsys after it, run together: their order within a group is not fixed
        assertEquals(setOf("dumpsys window windows", "dumpsys window policy"), d.log.take(2).toSet())
        assertEquals(listOf("screencap", "tree"), d.log.subList(2, 4))
        assertEquals(setOf("screencap", "dumpsys window windows"), d.log.drop(4).toSet())
        assertEquals(6, d.log.size)
        val image = assertNotNull(c.screenImage)
        assertEquals(ScreenImageState.PRESENT, image.state)
        assertEquals(1080 to 2400, image.widthPx to image.heightPx)
        assertEquals(b.toList(), Base64.getDecoder().decode(image.data).toList())
        assertEquals(AlignmentKind.ALIGNED, image.alignment?.kind)
        assertEquals(1_000L, image.takenAtMs)
        assertEquals(listOf("Taskbar", "StatusBar", "$pkg/$pkg.MainActivity"), c.screenWindows!!.map { it.name })
        assertEquals(0, c.screenWindows!!.last().treeWindow)
        assertEquals(tree.windows, c.windows)
    }

    @Test
    fun `a still screen has no statements`() {
        assertEquals(emptyList(), Device().run().codes())
    }

    @Test
    fun `a window that appeared during the capture is named`() {
        val c = Device(windows = listOf("portrait", "toast")).run()
        val changed = c.degraded!!.single { it.reason.startsWith(DegradationCodes.SCREEN_CHANGED_DURING_CAPTURE) }
        assertTrue("Toast appeared" in changed.reason, changed.reason)
    }

    @Test
    fun `pixels that changed in the app's window give the box`() {
        val c = Device(images = listOf({ png() }, { png(spot = Rect(200, 300, 400, 500)) })).run()
        val changed = c.degraded!!.single { it.reason.startsWith(DegradationCodes.SCREEN_CHANGED_DURING_CAPTURE) }
        assertTrue("[200,300][400,500]" in changed.reason, changed.reason)
    }

    // D-277 (014 FR-016): a popup that is still listed on both looks but already closing changes pixels inside its own
    // area only; the statement names the window that holds the changed area, not just the box.
    private fun window(name: String, bounds: Rect, kind: ScreenWindowKind, z: Int) =
        ScreenWindow(name = name, owner = pkg, app = true, kind = kind, type = "APPLICATION", bounds = bounds, zOrder = z)

    @Test
    fun `pixels that changed inside a window that is still listed name that window`() {
        val activity = window("MainActivity", Rect(0, 0, 1080, 2400), ScreenWindowKind.ACTIVITY, 1)
        val popup = window("PopupWindow:96d5b89", Rect(0, 268, 582, 655), ScreenWindowKind.POPUP, 0)
        val windows = listOf(popup, activity)
        val text = Device().capture.changes(windows, windows, png(), png(spot = Rect(0, 268, 582, 655)))!!
        assertTrue("[0,268][582,655]" in text, text)
        assertTrue("PopupWindow:96d5b89" in text, text)
        assertTrue("MainActivity" !in text, "the smallest window that holds the area: $text")
    }

    @Test
    fun `pixels that changed in the activity name the activity`() {
        val activity = window("MainActivity", Rect(0, 0, 1080, 2400), ScreenWindowKind.ACTIVITY, 1)
        val popup = window("PopupWindow:96d5b89", Rect(0, 268, 582, 655), ScreenWindowKind.POPUP, 0)
        val windows = listOf(popup, activity)
        val text = Device().capture.changes(windows, windows, png(), png(spot = Rect(700, 1000, 900, 1200)))!!
        assertTrue("MainActivity" in text && "PopupWindow" !in text, text)
    }

    // D-307: a statement "the app's pixels changed" is not made of a clock tick in the status bar of an edge-to-edge activity. Only bars that
    // are on screen at that moment (the same windows list) are left out; where the list does not name one, its strip is the app's.
    private fun bar(name: String, bounds: Rect) = window(name, bounds, ScreenWindowKind.SYSTEM, 0).copy(app = false, owner = "com.android.systemui")

    @Test
    fun `a clock tick in the status bar of an edge-to-edge activity is not a change of the app`() {
        val activity = window("MainActivity", Rect(0, 0, 1080, 2400), ScreenWindowKind.ACTIVITY, 1)
        val status = bar("StatusBar", Rect(0, 0, 1080, 121))
        val tick = png(spot = Rect(62, 46, 82, 74))
        assertNull(Device().capture.changes(listOf(status, activity), listOf(status, activity), png(), tick))
        // the bar hidden (fullscreen): not in the list, so its strip is the app's and counts
        assertTrue("[62,46][82,74]" in Device().capture.changes(listOf(activity), listOf(activity), png(), tick)!!)
        // a list that does not name the bar (or cannot be read): compared as before
        assertTrue("[62,46][82,74]" in Device().capture.changes(emptyList(), listOf(activity), png(), tick)!!)
    }

    @Test
    fun `a change that straddles the status bar reports its part below it, and the navigation bar and the taskbar are left out too`() {
        val activity = window("MainActivity", Rect(0, 0, 1080, 2400), ScreenWindowKind.ACTIVITY, 1)
        val windows = listOf(bar("StatusBar", Rect(0, 0, 1080, 121)), bar("NavigationBar0", Rect(0, 2337, 1080, 2400)), bar("Taskbar", Rect(0, 2253, 1080, 2400)), activity)
        val text = Device().capture.changes(windows, windows, png(), png(spot = Rect(100, 100, 200, 300)))!!
        assertTrue("[100,121][200,300]" in text, text)
        assertNull(Device().capture.changes(windows, windows, png(), png(spot = Rect(100, 2300, 200, 2390))))
    }

    @Test
    fun `an image that cannot be decoded is still returned, the comparison is stated as not made`() {
        val broken = png().copyOf(64)
        val c = Device(images = listOf({ broken }, { png() })).run()
        assertEquals(ScreenImageState.PRESENT, c.screenImage!!.state)
        val changed = c.degraded!!.single { it.reason.startsWith(DegradationCodes.SCREEN_CHANGED_DURING_CAPTURE) }
        assertTrue("could not be compared" in changed.reason, changed.reason)
    }

    @Test
    fun `a secure window blocks the image - nothing is taken, the tree is returned`() {
        val d = Device(windows = listOf("secure", "secure"), images = emptyList())
        val c = d.run()
        assertEquals(ScreenImageState.BLOCKED, c.screenImage!!.state)
        assertNull(c.screenImage!!.data)
        assertTrue("screencap" !in d.log)
        assertTrue(DegradationCodes.SCREEN_BLOCKED in c.codes())
        assertEquals(tree.windows, c.windows)
    }

    @Test
    fun `the screen off - not taken, stated, no screencap`() {
        val d = Device(policy = "policy-off", images = emptyList())
        val c = d.run()
        assertEquals(ScreenImageState.NOT_TAKEN, c.screenImage!!.state)
        assertTrue(DegradationCodes.SCREEN_OFF in c.codes())
        assertTrue("screencap" !in d.log)
    }

    @Test
    fun `the lock screen showing is stated, the image is still taken`() {
        val c = Device(policy = "policy-locked").run()
        assertEquals(ScreenImageState.PRESENT, c.screenImage!!.state)
        assertTrue(DegradationCodes.SCREEN_LOCKED in c.codes())
    }

    @Test
    fun `a failed screencap keeps the tree and says why`() {
        val c = Device(images = listOf({ png() }, { error("device offline") })).run()
        assertEquals(ScreenImageState.NOT_TAKEN, c.screenImage!!.state)
        assertTrue("device offline" in c.screenImage!!.reason!!)
        assertTrue(DegradationCodes.SCREEN_NOT_TAKEN in c.codes())
        assertEquals(tree.windows, c.windows)
    }

    @Test
    fun `bounds that do not match the windows on screen are stated`() {
        val odd = tree.copy(windows = listOf(tree.windows.single().copy(root = ViewNode(id = 1, bounds = Rect(0, 0, 700, 300), className = "D"))))
        val c = Device().run(base = odd)
        assertEquals(AlignmentKind.NOT_ALIGNED, c.screenImage!!.alignment!!.kind)
        assertTrue(DegradationCodes.SCREEN_NOT_ALIGNED in c.codes())
    }

    private fun filtered(root: Rect?, matches: Int = 1) = tree.copy(
        windows = emptyList(),
        filtersApplied = true,
        matches = List(matches) { i ->
            val node = ViewNode(id = 10L + i, bounds = Rect(10, 10, 200, 100), className = "Text")
            val ancestors = root?.let { listOf(io.yamsergey.dta.protocol.layout.AncestorRef("view", "DecorView", 1, it)) }.orEmpty()
            io.yamsergey.dta.protocol.layout.Match(0, node, ancestors)
        },
    )

    @Test
    fun `a filtered capture is aligned by the root bounds its matches carry`() {
        val c = Device().run(base = filtered(Rect(0, 0, 1080, 2400)))
        assertEquals(AlignmentKind.ALIGNED, c.screenImage!!.alignment!!.kind)
        assertTrue(DegradationCodes.SCREEN_NOT_ALIGNED !in c.codes())
        assertEquals(listOf(0), c.screenWindows!!.mapNotNull { it.treeWindow })
    }

    @Test
    fun `a filtered capture with a shifted root is an offset`() {
        val c = Device().run(base = filtered(Rect(0, -121, 1080, 2279)))
        assertEquals(AlignmentKind.OFFSET, c.screenImage!!.alignment!!.kind)
        assertTrue(DegradationCodes.SCREEN_NOT_ALIGNED !in c.codes())
    }

    @Test
    fun `a match with no ancestors is its window's root`() {
        val base = filtered(null).let { it.copy(matches = it.matches!!.map { m -> m.copy(node = ViewNode(id = 1, bounds = Rect(0, 0, 1080, 2400), className = "D")) }) }
        assertEquals(AlignmentKind.ALIGNED, Device().run(base = base).screenImage!!.alignment!!.kind)
    }

    @Test
    fun `a filtered capture with no match states no alignment, and no not-aligned claim`() {
        val c = Device().run(base = filtered(null, matches = 0))
        assertEquals(ScreenImageState.PRESENT, c.screenImage!!.state)
        assertEquals(null, c.screenImage!!.alignment)
        assertTrue(DegradationCodes.SCREEN_NOT_ALIGNED !in c.codes())
    }

    @Test
    fun `file mode writes the png and gives path, size and sha256 instead of data`() {
        val file = File(Files.createTempDirectory("screen").toFile(), "s.png")
        val c = Device().run(output = file.path)
        val image = c.screenImage!!
        assertNull(image.data)
        assertEquals(file.path, image.file!!.path)
        assertEquals(file.length(), image.file!!.sizeBytes)
        assertEquals(64, image.file!!.sha256.length)
        assertEquals(1080 to 2400, ScreenDiff.size(file.readBytes()))
    }

    /**
     * D-149: the host commands around the tree do not depend on each other where they can start together: the two dumpsys before the
     * tree, the second screencap and the last dumpsys after it. Each command takes 120 ms here; the most that ran at once is counted
     * (a sequential capture never has two), and the order of the steps that do depend on each other stays: image A after the
     * windows and policy, the tree after image A.
     */
    @Test
    fun `independent host commands start together, dependent ones keep their order`() {
        val running = java.util.concurrent.atomic.AtomicInteger()
        val most = java.util.concurrent.atomic.AtomicInteger()
        val phases = java.util.Collections.synchronizedList(mutableListOf<String>())
        val peaks = java.util.Collections.synchronizedList(mutableListOf<Int>())
        fun command(name: String): Int {
            val now = running.incrementAndGet()
            most.updateAndGet { maxOf(it, now) }
            phases += "start $name"
            Thread.sleep(120)
            running.decrementAndGet()
            phases += "end $name"
            return now
        }
        val windows = mutableListOf("portrait", "portrait")
        val capture = ScreenCapture(
            dumpsys = { _, args -> command("dumpsys ${args.last()}"); if (args == listOf("window", "policy")) res("policy-on") else res(synchronized(windows) { windows.removeAt(0) }) },
            screencap = { _ -> command("screencap"); png() },
            clock = { 1_000L },
        )
        runBlocking {
            capture.capture("emulator-5554", pkg, null) {
                peaks += most.getAndSet(0)   // the peak before the tree: the two dumpsys together
                phases += "tree"
                tree
            }
        }
        peaks += most.get()
        // the order that matters: A starts after both before-commands ended, the tree after A ended
        val log = phases.toList()
        assertTrue(log.indexOf("start screencap") > log.indexOf("end dumpsys windows") && log.indexOf("start screencap") > log.indexOf("end dumpsys policy"), "image A after the windows and the policy: $log")
        assertTrue(log.indexOf("tree") > log.indexOf("end screencap"), "the tree after image A: $log")
        assertTrue(peaks[0] >= 2, "before the tree: windows and policy ran at once, peak ${peaks[0]}")
        assertTrue(peaks[1] >= 2, "after the tree: image B and the windows ran at once, peak ${peaks[1]}")
    }

    /** D-149 (b): a capture says what each step cost, in one line, when asked to. */
    @Test
    fun `a capture logs one line with the time of each step`() {
        val lines = mutableListOf<String>()
        val capture = ScreenCapture(
            dumpsys = { _, args -> if (args == listOf("window", "policy")) res("policy-on") else res("portrait") },
            screencap = { _ -> png() },
            clock = { 1_000L },
            log = { lines += it },
        )
        runBlocking { capture.capture("emulator-5554", pkg, null) { tree } }
        val line = lines.single()
        for (step in listOf("dumpsys windows+policy", "screencap A", "tree", "screencap B + dumpsys windows", "total")) assertTrue(step in line, "$step in: $line")
    }
}
