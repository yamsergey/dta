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

    private val encrypted = """<map>
        <string name="__androidx_security_crypto_encrypted_prefs_key_keyset__">12a901</string>
        <string name="__androidx_security_crypto_encrypted_prefs_value_keyset__">128801</string>
        <string name="AVymxzKLgkKtVwot07V9FVW3zoSneOuf5uc=">AQ4oYk</string>
    </map>"""

    @Test
    fun `an encrypted file is listed as readable only while the app runs, with no keys counted`() {
        val info = SharedPrefsXml.store("secure", "/x/secure.xml", 1274, encrypted, "Channel Fixture", "read from the file")
        kotlin.test.assertEquals("encrypted", info.flavor)
        kotlin.test.assertEquals(io.yamsergey.dta.protocol.data.Access.UNREADABLE, info.access)
        kotlin.test.assertEquals("encrypted: readable only while Channel Fixture runs", info.accessNote)
        kotlin.test.assertNull(info.entries)
    }

    @Test
    fun `an encrypted file read from disk gives no values, it says why`() {
        val error = kotlin.test.assertFailsWith<IllegalStateException> { SharedPrefsXml.entries(encrypted, "Channel Fixture") }
        kotlin.test.assertEquals("encrypted: readable only while Channel Fixture runs", error.message)
    }

    @Test
    fun `a plain file keeps its keys`() {
        val xml = """<map><string name="theme">light</string></map>"""
        val info = SharedPrefsXml.store("settings", "/x/settings.xml", 10, xml, "App", "read from the file")
        kotlin.test.assertEquals("plain" to 1, info.flavor to info.entries)
        kotlin.test.assertEquals(listOf("theme"), SharedPrefsXml.entries(xml, "App").map { it.key })
    }
}
