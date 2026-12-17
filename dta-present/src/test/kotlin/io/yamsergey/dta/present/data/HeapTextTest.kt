package io.yamsergey.dta.present.data

import io.yamsergey.dta.protocol.data.HeapChange
import io.yamsergey.dta.protocol.data.HeapClassRow
import io.yamsergey.dta.protocol.data.HeapCompareAnswer
import io.yamsergey.dta.protocol.data.HeapComparison
import io.yamsergey.dta.protocol.data.HeapComparisonRow
import io.yamsergey.dta.protocol.data.HeapDroppedInfo
import io.yamsergey.dta.protocol.data.HeapFilter
import io.yamsergey.dta.protocol.data.HeapLeftOut
import io.yamsergey.dta.protocol.data.HeapListAnswer
import io.yamsergey.dta.protocol.data.HeapOrigin
import io.yamsergey.dta.protocol.data.HeapSnapshotAnswer
import io.yamsergey.dta.protocol.data.HeapSnapshotInfo
import io.yamsergey.dta.protocol.data.HeapSnapshotSummary
import io.yamsergey.dta.protocol.data.HeapTotals
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Feature 074 (C1): the CLI text of the heap answers states the pause, the warning and what step 1 does not know. */
class HeapTextTest {
    private fun answer(pause: Long, warning: String? = null, dropped: String? = null) = HeapSnapshotAnswer(
        snapshot = HeapSnapshotSummary(
            "s1", "base", "r1", 0, pause, false, HeapTotals(1000, 64_000), 2,
            listOf(HeapClassRow("com.x.A", null, HeapOrigin.APP, 10, 4096), HeapClassRow("byte[]", null, HeapOrigin.PLATFORM, 5, 1024)),
            notes = listOf("note one"),
        ),
        pauseMs = pause, warning = warning, dropped = dropped,
    )

    @Test fun snapshotStatesPauseAlwaysAndWarning() {
        val t = HeapText.snapshot(answer(18))
        assertTrue(t.contains("paused the app 18 ms"))
        assertFalse(t.contains("WARNING"))
        assertTrue(t.contains("com.x.A") && t.contains("4.0 KB") || t.contains("com.x.A"))
        assertTrue(t.contains("not known"))
        assertTrue(t.contains("boot image") && t.contains("did not allocate"))
        val w = HeapText.snapshot(answer(150, warning = "The app's threads were stopped for 150 ms by this walk.", dropped = "Snapshot s1 was dropped."))
        assertTrue(w.contains("150 ms") && w.contains("stopped for 150 ms"))
        assertTrue(w.contains("was dropped"))
    }

    @Test fun listShowsSnapshotsAndDropped() {
        val t = HeapText.list(HeapListAnswer("r1", listOf(HeapSnapshotInfo("s2", "after", 0, 20, 10, 100)), listOf(HeapDroppedInfo("s1", null))))
        assertTrue(t.contains("s2") && t.contains("after") && t.contains("20 ms"))
        assertTrue(t.contains("dropped") && t.contains("s1"))
        assertTrue(HeapText.list(HeapListAnswer(note = "No snapshot has been taken")).contains("No snapshot"))
    }

    @Test fun compareShowsRowsDeltasAndLeftOut() {
        val c = HeapComparison(
            "s1", "s2", "r1",
            listOf(HeapComparisonRow("com.x.Leak", null, HeapOrigin.APP, 1, 4, 10, 40, HeapChange.GREW)),
            HeapFilter(), HeapLeftOut(byOrigin = 3, bytesDelta = 99), 5, 3, 30,
        )
        val t = HeapText.compare(HeapCompareAnswer(c, c.leftOut.describe()))
        assertTrue(t.contains("com.x.Leak") && t.contains("+3") && t.contains("+30"))
        assertTrue(t.contains("left out"))
        assertTrue(t.contains("not known"))
        assertTrue(t.contains("boot image") && t.contains("did not allocate"))
    }

    @Test fun compareShowsTheNotesOfB() {
        val c = HeapComparison("s1", "s2", "r1", emptyList(), HeapFilter(), HeapLeftOut(), 5, 3, 30)
        val t = HeapText.compare(HeapCompareAnswer(c, c.leftOut.describe(), listOf("3 objects of DTA itself left out (96 bytes)")))
        assertTrue(t.contains("3 objects of DTA itself left out (96 bytes)"), t)
    }

    @Test fun instancesStateLiveNowLinksAndWhatStepOneDoesNotKnow() {
        val a = io.yamsergey.dta.protocol.data.HeapInstancesAnswer(
            "com.x.Leak", 2, 0,
            listOf(
                io.yamsergey.dta.protocol.data.HeapInstance(4294967297, "com.x.Leak", 24, io.yamsergey.dta.protocol.data.HeapLink("activity", "ab12"), "destroyed"),
                io.yamsergey.dta.protocol.data.HeapInstance(4294967298, "com.x.Leak", 24),
            ),
            "Live objects now, not as they were at any snapshot.",
        )
        val t = HeapText.instances(a)
        assertTrue(t.contains("4294967297") && t.contains("destroyed") && t.contains("activity ab12"))
        assertTrue(t.contains("2 instances") && t.contains("not as they were"))
        assertTrue(t.contains("Not known") && t.contains("boot image"))
    }

    @Test fun fieldsShowNamesTypesAndValuesOnlyWhenPresent() {
        val f = io.yamsergey.dta.protocol.data.HeapFields(
            4294967297, "com.x.Leak",
            listOf(
                io.yamsergey.dta.protocol.data.HeapField("title", "com.x.Leak", "java.lang.String", false, null, 4),
                io.yamsergey.dta.protocol.data.HeapField("count", "com.x.Base", "int", true, kotlinx.serialization.json.JsonPrimitive(3)),
            ),
        )
        val t = HeapText.fields(io.yamsergey.dta.protocol.data.HeapFieldsAnswer(f, true, "note here", io.yamsergey.dta.protocol.network.RedactionInfo(masked = listOf(io.yamsergey.dta.protocol.network.MaskedLocation("p", "abcabcabcabc", 3)))))
        assertTrue(t.contains("title") && t.contains("java.lang.String") && t.contains("length 4"))
        assertTrue(t.contains("static") && t.contains("= 3") && t.contains("com.x.Base"))
        assertTrue(t.contains("Redacted for agents") && t.contains("1 values masked") && t.contains("note here") && t.contains("Not known"))
    }

    @Test fun aReferenceFieldShowsTheIdToOpenAndItsClass() {
        val a = io.yamsergey.dta.protocol.data.HeapFieldsAnswer(
            io.yamsergey.dta.protocol.data.HeapFields(1, "x.A", listOf(io.yamsergey.dta.protocol.data.HeapField("next", "x.A", "x.B", ref = 4294967300, refClass = "x.B"))),
            true, "note",
        )
        val text = HeapText.fields(a)
        assertTrue("next: x.B  -> 4294967300 x.B" in text, text)
    }

    /** 078: elements are called elements, with their number and the page, and a map's key stands before its value. */
    @Test fun aCollectionsTextSaysElementsAndKeys() {
        fun f(name: String, type: String, value: String? = null, ref: Long? = null, key: io.yamsergey.dta.protocol.data.HeapField? = null) =
            io.yamsergey.dta.protocol.data.HeapField(name, "java.util.HashMap", type, value = value?.let { kotlinx.serialization.json.JsonPrimitive(it) }, ref = ref, refClass = type.takeIf { ref != null }, key = key)
        val fields = io.yamsergey.dta.protocol.data.HeapFields(7, "java.util.HashMap", listOf(
            f("[5]", "java.lang.String", "Alpha", key = f("key", "java.lang.String", "k5")),
            f("[6]", "com.x.Item", ref = 42, key = f("key", "com.x.Id", ref = 41)),
        ), elements = 3000, offset = 5)
        val t = HeapText.fields(io.yamsergey.dta.protocol.data.HeapFieldsAnswer(fields, true, "note"))
        assertTrue("Instance 7 of java.util.HashMap: 3000 elements, [5] to [6] shown." in t, t)
        assertTrue("""  [5] "k5": java.lang.String  = "Alpha"""" in t, t)
        assertTrue("  [6] -> 41 com.x.Id: com.x.Item  -> 42 com.x.Item" in t, t)
        val none = HeapText.fields(io.yamsergey.dta.protocol.data.HeapFieldsAnswer(fields.copy(fields = emptyList(), elements = 0, offset = 0), true, "note"))
        assertTrue("java.util.HashMap: 0 elements." in none, none)
    }
}
