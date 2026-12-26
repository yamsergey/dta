package io.yamsergey.dta.sidecar.ui.layout

import io.yamsergey.dta.protocol.layout.Alignment
import io.yamsergey.dta.protocol.layout.AlignmentKind
import io.yamsergey.dta.protocol.layout.CaptureSource
import io.yamsergey.dta.protocol.layout.ComposeNode
import io.yamsergey.dta.protocol.layout.Interaction
import io.yamsergey.dta.protocol.layout.LayoutCapture
import io.yamsergey.dta.protocol.layout.Node
import io.yamsergey.dta.protocol.layout.Rect
import io.yamsergey.dta.protocol.layout.Screen
import io.yamsergey.dta.protocol.layout.ScreenImage
import io.yamsergey.dta.protocol.layout.ScreenImageState
import io.yamsergey.dta.protocol.layout.ViewNode
import io.yamsergey.dta.protocol.layout.Visibility
import io.yamsergey.dta.protocol.layout.Window
import io.yamsergey.dta.protocol.layout.WindowType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Layout screen's model (feature 081, US6): a flat tree, selection both ways through bounds, node details. */
class LayoutModelTest {
    private fun rect(l: Int, t: Int, r: Int, b: Int) = Rect(l, t, r, b)

    private val row = ComposeNode(
        id = 5, bounds = rect(0, 336, 1080, 804), name = "PlaceRow", role = "Button", text = "Oslo · Norway",
        contentDescription = "Oslo, Norway", interactions = listOf(Interaction.CLICKABLE), sourceFile = "PlacesScreen.kt", lineNumber = 84,
    )
    private val row2 = ComposeNode(id = 6, bounds = rect(0, 804, 1080, 1272), name = "PlaceRow", text = "Oslo · US", sourceFile = "PlacesScreen.kt", lineNumber = 84)
    private val list = ComposeNode(id = 4, bounds = rect(0, 300, 1080, 1800), name = "LazyColumn", children = listOf(row, row2))
    private val field = ComposeNode(id = 3, bounds = rect(0, 150, 1080, 300), name = "TextField", text = "osl", testTag = "search")
    private val screenNode = ComposeNode(id = 2, bounds = rect(0, 0, 1080, 1800), name = "PlacesScreen", children = listOf(field, list))
    private val host = ViewNode(id = 1, bounds = rect(0, 0, 1080, 1920), className = "android.widget.FrameLayout", resourceId = "android:id/content", children = listOf(screenNode))
    private val hidden = ViewNode(id = 9, bounds = rect(0, 0, 1080, 1920), className = "android.view.View", visibility = Visibility.INVISIBLE)

    private fun capture(image: ScreenImage? = ScreenImage(ScreenImageState.PRESENT, 1080, 1920), vararg extra: Window) = LayoutCapture(
        screen = Screen(1080, 1920, 3f, "com.example.PlacesActivity"),
        source = CaptureSource.SIDEKICK,
        windows = listOf(Window("main", WindowType.APPLICATION, 0, host)) + extra,
        screenImage = image,
    )

    @Test
    fun `rows are the tree in order with depth, collapsed children hidden`() {
        val m = LayoutModel(capture())
        m.expandAll()
        assertEquals(listOf("FrameLayout", "PlacesScreen", "TextField", "LazyColumn", "PlaceRow", "PlaceRow"), m.rows.map { it.name })
        assertEquals(listOf(0, 1, 2, 2, 3, 3), m.rows.map { it.depth })
        m.toggle(3)
        assertEquals(listOf("FrameLayout", "PlacesScreen", "TextField", "LazyColumn"), m.rows.map { it.name })
        assertTrue(m.rows[3].expandable && !m.rows[3].expanded)
        assertTrue(!m.rows[2].expandable)
    }

    @Test
    fun `a row says its text and a View its resource id`() {
        val m = LayoutModel(capture())
        m.expandAll()
        assertEquals("\"osl\"", m.rows[2].hint)
        assertEquals("content", m.rows[0].hint)
        assertEquals("\"Oslo · Norway\"", m.rows[4].hint)
    }

    @Test
    fun `choosing a row highlights its bounds on the screenshot`() {
        val m = LayoutModel(capture())
        m.expandAll()
        m.selectRow(4)
        assertEquals(LayoutModel.Box(0f, 336f, 1080f, 804f), m.highlight)
    }

    @Test
    fun `the highlight follows the alignment of the picture`() {
        val image = ScreenImage(ScreenImageState.PRESENT, 540, 960, alignment = Alignment(AlignmentKind.SCALED, dx = 0, dy = 0, scale = 0.5f))
        val m = LayoutModel(capture(image))
        m.expandAll()
        m.selectRow(4)
        assertEquals(LayoutModel.Box(0f, 168f, 540f, 402f), m.highlight)
        val off = LayoutModel(capture(ScreenImage(ScreenImageState.PRESENT, 1080, 1920, alignment = Alignment(AlignmentKind.OFFSET, dx = 0, dy = -100))))
        off.expandAll(); off.selectRow(4)
        assertEquals(LayoutModel.Box(0f, 236f, 1080f, 704f), off.highlight)
    }

    @Test
    fun `touching the screenshot chooses the deepest node and shows its row`() {
        val m = LayoutModel(capture())
        m.selectAt(500f, 500f)
        assertEquals("PlaceRow", m.selectedRow?.name)
        assertEquals(5L, m.selected?.id)
        assertTrue(m.rows.any { it.node.id == 5L }, "its ancestors were opened so the row is in the list")
        m.selectAt(500f, 1000f)
        assertEquals(6L, m.selected?.id)
        m.selectAt(500f, 200f)
        assertEquals("TextField", m.selectedRow?.name)
    }

    @Test
    fun `touching outside every node or on an invisible node changes nothing`() {
        val m = LayoutModel(capture(ScreenImage(ScreenImageState.PRESENT, 1080, 1920), Window("over", WindowType.DIALOG, 1, hidden)))
        m.selectAt(500f, 500f)
        assertEquals(5L, m.selected?.id, "the invisible dialog layer is not hit")
        m.selectAt(2000f, 5000f)
        assertEquals(5L, m.selected?.id)
    }

    @Test
    fun `a later window is above an earlier one`() {
        val dialogNode = ViewNode(id = 20, bounds = rect(100, 400, 900, 900), className = "android.widget.TextView", text = "Are you sure?")
        val dialog = Window("dialog", WindowType.DIALOG, 1, ViewNode(id = 19, bounds = rect(100, 400, 900, 900), className = "android.widget.LinearLayout", children = listOf(dialogNode)))
        val m = LayoutModel(capture(ScreenImage(ScreenImageState.PRESENT, 1080, 1920), dialog))
        m.selectAt(500f, 500f)
        assertEquals(20L, m.selected?.id)
    }

    @Test
    fun `details of a Compose node name text, bounds, dp size, clickable, semantics and the place in the code`() {
        val m = LayoutModel(capture())
        m.expandAll(); m.selectRow(4)
        assertEquals("PlaceRow", m.detailsTitle)
        assertEquals("PlacesScreen.kt:84 · in LazyColumn", m.detailsSubtitle)
        val d = m.details.toMap()
        assertEquals("Oslo · Norway", d["text"])
        assertEquals("0, 336 – 1080, 804 px", d["bounds"])
        assertEquals("360 × 156 dp", d["size"])
        assertEquals("yes", d["clickable"])
        assertEquals("Button \"Oslo, Norway\"", d["semantics"])
    }

    @Test
    fun `details of a View say the class and the resource and that there is no code place for Views`() {
        val m = LayoutModel(capture())
        m.expandAll(); m.selectRow(0)
        assertEquals("FrameLayout", m.detailsTitle)
        assertEquals("android.widget.FrameLayout · android:id/content", m.detailsSubtitle)
        val d = m.details.toMap()
        assertEquals("no", d["clickable"])
        assertNull(d["semantics"])
        assertTrue(d["code"]!!.contains("Compose"), d["code"])
    }

    @Test
    fun `a test tag is part of the semantics`() {
        val m = LayoutModel(capture())
        m.expandAll(); m.selectRow(2)
        assertEquals("tag \"search\"", m.details.toMap()["semantics"])
    }

    @Test
    fun `without a picture the tree still works and nothing is highlighted`() {
        val m = LayoutModel(capture(image = null))
        m.expandAll(); m.selectRow(4)
        assertNull(m.highlight)
        assertNotNull(m.selected)
        assertTrue(!m.hasImage)
    }

    @Test
    fun `a blocked picture says why`() {
        val m = LayoutModel(capture(ScreenImage(ScreenImageState.BLOCKED, reason = "A secure window is on screen")))
        assertTrue(!m.hasImage)
        assertEquals("A secure window is on screen", m.imageNote)
    }

    @Test
    fun `what the capture could not give is stated in words`() {
        val m = LayoutModel(capture().copy(degraded = listOf(io.yamsergey.dta.protocol.rpc.DegradationMarker("layout", "compose-tooling-absent"), io.yamsergey.dta.protocol.rpc.DegradationMarker("layout", "some-new-code"))))
        assertTrue(m.notes[0].contains("ui-tooling-data"), m.notes.toString())
        assertEquals("some new code", m.notes[1])
    }

    @Test
    fun `why there is no picture is said once`() {
        val m = LayoutModel(capture(ScreenImage(ScreenImageState.NOT_TAKEN, reason = "the app has no visible window"))
            .copy(degraded = listOf(io.yamsergey.dta.protocol.rpc.DegradationMarker("layout", "screen not taken: the app has no visible window"))))
        assertEquals("the app has no visible window", m.imageNote)
        assertEquals(emptyList(), m.notes)
    }

    @Test
    fun `older captures deleted are stated with their count`() {
        assertNull(olderCapturesNote(0))
        assertEquals("The last 5 captures are kept: 1 older one was deleted.", olderCapturesNote(1))
        assertEquals("The last 5 captures are kept: 3 older ones were deleted.", olderCapturesNote(3))
    }

    @Test
    fun `the first three levels are open at the start, the fourth is listed closed`() {
        val m = LayoutModel(capture())
        assertEquals(listOf(0, 1, 2, 2, 3, 3), m.rows.map { it.depth })
        assertTrue(m.rows.none { it.expanded && it.depth >= 3 })
    }

    @Test
    fun `the picture says it holds the app's own windows only, and nothing is said without a picture`() {
        assertTrue(LayoutModel(capture()).pictureNote!!.contains("notification shade"))
        assertNull(LayoutModel(capture(image = null)).pictureNote)
    }

    @Test
    fun `the chosen node and the open rows go to the model built again`() {
        val first = LayoutModel(capture())
        first.expandAll()
        first.selectRow(first.rows.lastIndex)
        val again = LayoutModel(capture())
        again.restore(first.state())
        assertEquals(first.detailsTitle, again.detailsTitle)
        assertEquals(first.rows.map { it.index to it.expanded }, again.rows.map { it.index to it.expanded })
        assertEquals(first.selectedRow!!.index, again.selectedRow!!.index)
    }

    @Test
    fun `the screen keeps them for the same capture, and the activity asks for them`() {
        val screen = java.io.File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/layout/LayoutScreen.kt").readText()
        val activity = java.io.File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/MainActivity.kt").readText()
        assertTrue("fun keep(): Kept?" in screen && "takeIf { it.captureId == id }" in screen)
        assertTrue("?: viewModels?.keep() ?: layout?.keep()" in activity)
        assertTrue("carried as? io.yamsergey.dta.sidecar.ui.layout.LayoutScreen.Kept" in activity)
    }

    @Test
    fun `the empty screen puts no possessive on the app's name`() {
        val screen = java.io.File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/layout/LayoutScreen.kt").readText()
        assertTrue("Capture the screen of ${'$'}{session.appLabel}" in screen)
        assertTrue("appLabel}'s" !in screen)
    }
}
