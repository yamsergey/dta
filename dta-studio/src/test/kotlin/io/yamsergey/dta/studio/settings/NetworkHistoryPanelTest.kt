package io.yamsergey.dta.studio.settings

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.yamsergey.dta.protocol.network.NetworkStorageStatus
import io.yamsergey.dta.protocol.network.OnDiskHistory
import io.yamsergey.dta.studio.network.NetworkStorageController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import java.awt.Component
import java.awt.Container
import java.util.concurrent.CopyOnWriteArrayList

/** 076 C2 (mockup board 6): Settings › Tools › DTA › Network history. */
class NetworkHistoryPanelTest : BasePlatformTestCase() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val state = MutableStateFlow(NetworkStorageController.State())
    private val sets = CopyOnWriteArrayList<Boolean>()
    private val deleted = CopyOnWriteArrayList<String>()
    private val asked = CopyOnWriteArrayList<String>()
    private var answer = false

    override fun tearDown() { scope.cancel(); super.tearDown() }

    private fun panel() = NetworkHistoryPanel(
        state, scope, onKeep = { sets += it }, preview = { "2 epochs, 40 entries, 5 bodies (1.0 MB)" }, delete = { deleted += "yes" },
        ask = { asked += it; answer }, ui = Dispatchers.Unconfined,
    )

    private fun status(keep: Boolean, disk: OnDiskHistory = OnDiskHistory(false)) =
        NetworkStorageController.State(NetworkStorageStatus(keep, if (keep) "disk" else "session", disk, "s"), watching = true)

    private fun all(c: Component): List<Component> = listOf(c) + ((c as? Container)?.components?.flatMap(::all) ?: emptyList())

    fun testTheTextsAreTheMockups() {
        val texts = all(panel()).mapNotNull { (it as? javax.swing.JLabel)?.text ?: (it as? javax.swing.AbstractButton)?.text }.joinToString("\n") { it.replace(Regex("<[^>]+>"), "") }
        for (t in listOf(
            "Where the history is kept",
            "Keep network history on disk",
            "Off: the history is kept only while DTA runs. It survives the app's restarts, crashes, reinstalls and new builds, like Preserve log in Chrome DevTools. What DTA writes for it is encrypted with a key that exists only in DTA's memory, so it can't be read once DTA stops, and it is deleted at the next start. On: it is also saved in the DTA home and survives DTA restarts. Turning it on saves what DTA shows now. The same switch is on the Network tab.",
            "Delete history on disk…",
            "History on disk holds values as sent, including tokens, cookies and keys. What agents see is set in Agents.",
        )) assertTrue("missing: $t\nin:\n$texts", t in texts)
    }

    fun testTheCheckboxFollowsTheDaemonAndTheDiskLineSaysWhatIsThere() {
        val p = panel()
        p.show(status(keep = false, OnDiskHistory(true, 14_900_000, 18_210, 1_796_920_800_000)))
        assertFalse(p.keep.isSelected)
        assertTrue(p.diskText, p.diskText.startsWith("On disk: 14.2 MB, saved before "))
        assertTrue(p.deleteLink.isVisible)
        p.show(status(keep = true))
        assertTrue(p.keep.isSelected)
        assertEquals("Nothing is saved on disk yet.", p.diskText)
        assertFalse(p.deleteLink.isVisible)
    }

    fun testTheCheckboxAsksTheDaemonAndWaitsForItsAnswer() {
        val p = panel()
        p.show(status(keep = false))
        p.keep.doClick()
        assertEquals(listOf(true), sets.toList())
        assertFalse("busy until the daemon answers", p.keep.isEnabled)
        p.show(status(keep = true))
        assertTrue(p.keep.isEnabled)
    }

    fun testDeleteAsksFirstWithWhatItWouldRemove() {
        val p = panel()
        p.show(status(keep = false, OnDiskHistory(true, 1_000_000, 5, 1)))
        answer = false
        kotlinx.coroutines.runBlocking { p.deleteNow().join() }
        assertEquals(listOf("2 epochs, 40 entries, 5 bodies (1.0 MB)"), asked.map { it.lines().first { l -> "epochs" in l }.trim() })
        assertTrue("nothing is deleted without a yes", deleted.isEmpty())
        answer = true
        kotlinx.coroutines.runBlocking { p.deleteNow().join() }
        assertEquals(1, deleted.size)
    }

    fun testAnErrorIsShown() {
        val p = panel()
        p.show(status(keep = false).copy(error = "Keep on disk stays off: copying bodies failed: No space left on device"))
        assertTrue(p.error.isVisible)
        assertTrue(p.error.text, "No space left" in p.error.text)
    }
}
