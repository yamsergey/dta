package io.yamsergey.dta.sidecar.link

import io.yamsergey.dta.protocol.data.PrefType
import kotlin.test.Test
import kotlin.test.assertEquals

/** SharedPreferences read from the file while the app is not running (feature 081, FR-042). */
class SharedPrefsXmlTest {
    private val xml = """<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <string name="last_place">oslo</string>
    <string name="note">a &amp; b &lt;c&gt;</string>
    <int name="count" value="3" />
    <long name="since" value="1766580062113" />
    <float name="ratio" value="0.5" />
    <boolean name="on" value="true" />
    <set name="tags">
        <string>x</string>
        <string>y</string>
    </set>
</map>"""

    @Test
    fun `every type is read with its key and sorted by key`() {
        val e = SharedPrefsXml.parse(xml)
        assertEquals(listOf("count", "last_place", "note", "on", "ratio", "since", "tags"), e.map { it.key })
        assertEquals(listOf(PrefType.INT, PrefType.STRING, PrefType.STRING, PrefType.BOOLEAN, PrefType.FLOAT, PrefType.LONG, PrefType.STRING_SET), e.map { it.type })
        assertEquals("3", e[0].value.toString())
        assertEquals("a & b <c>", (e[2].value as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("[\"x\",\"y\"]", e[6].value.toString())
    }

    @Test
    fun `an empty map has no keys`() {
        assertEquals(0, SharedPrefsXml.parse("<map />").size)
    }
}
