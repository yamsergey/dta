package io.yamsergey.dta.sidecar

import io.yamsergey.dta.sidecar.bridge.SidecarShortcuts
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The sidecar is a guest (feature 081, FR guest rules): its UI runs in its own process, it holds no service and asks
 * for no permission, and every component of it is off below Android 9 and in builds that do not turn it on.
 * Read from the library's merged manifest and its resources.
 */
class ManifestTest {
    private val ns = "http://schemas.android.com/apk/res/android"
    private val manifest: Element = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        .newDocumentBuilder().parse(File(System.getProperty("dta.sidecar.manifest"))).documentElement
    private val res = File(System.getProperty("dta.sidecar.res"))

    private fun Element.attr(name: String): String? = getAttributeNS(ns, name).takeIf { it.isNotEmpty() }
    private fun all(tag: String): List<Element> = (0 until manifest.getElementsByTagName(tag).length).map { manifest.getElementsByTagName(tag).item(it) as Element }

    /** The components this module declares (the sidekick's are in the merged manifest too). */
    private fun ours(tag: String) = all(tag).filter { it.attr("name").orEmpty().startsWith("io.yamsergey.dta.sidecar.") }

    @Test
    fun `no permission, and one service only which is the empty keep-alive`() {
        assertEquals(listOf("io.yamsergey.dta.sidecar.bridge.SidecarKeepAlive"), all("service").mapNotNull { it.attr("name") }.filter { it.startsWith("io.yamsergey.dta.sidecar.") })
        assertTrue(all("uses-permission").isEmpty() && all("uses-permission-sdk-23").isEmpty(), "permissions asked: ${all("uses-permission").map { it.attr("name") }}")
    }

    @Test
    fun `the interface lives in its own process and task`() {
        val activities = ours("activity")
        assertTrue(activities.isNotEmpty(), "the sidecar declares its activity")
        activities.forEach { a ->
            assertEquals(":dta", a.attr("process"), "${a.attr("name")} runs in :dta")
            assertTrue(!a.attr("taskAffinity").isNullOrBlank(), "${a.attr("name")} has its own task affinity")
            assertEquals("false", a.attr("exported"), "${a.attr("name")} is reached through the launcher alias only")
        }
    }

    @Test
    fun `the launcher alias opens it and offers the shortcuts`() {
        val alias = ours("activity-alias").single()
        assertTrue(alias.attr("targetActivity").orEmpty().startsWith("io.yamsergey.dta.sidecar."))
        assertEquals("true", alias.attr("exported"))
        assertTrue(alias.attr("label").orEmpty().startsWith("@string/"), "the label is a resource the app can override with its own name")
        assertNotNull(alias.attr("icon"))
        val actions = (0 until alias.getElementsByTagName("action").length).map { (alias.getElementsByTagName("action").item(it) as Element).attr("name") }
        assertTrue("android.intent.action.MAIN" in actions)
        assertEquals(1, alias.getElementsByTagName("intent-filter").length, "the alias is the launcher icon only: an app that hides it loses nothing else")
        assertEquals(0, alias.getElementsByTagName("meta-data").length, "static XML shortcuts are rejected by Android (extra tags without a target package); they are published as dynamic ones")
    }

    @Test
    fun `the shortcuts are Network, Data, Capture screen and Rules, each opening its screen`() {
        assertEquals(listOf("network", "data", "capture", "rules"), SidecarShortcuts.all.map { it.id })
        assertEquals(listOf("network", "data", "capture", "rules"), SidecarShortcuts.all.map { it.screen })
        SidecarShortcuts.all.forEach { assertEquals("io.yamsergey.dta.sidecar.OPEN", SidecarShortcuts.target("com.example.app", it).action) }
        assertEquals("com.example.app", SidecarShortcuts.target("com.example.app", SidecarShortcuts.all[0]).packageName)
    }

    @Test
    fun `the bridge is in the app's own process and reached by no other app`() {
        val provider = ours("provider").single { it.attr("name").orEmpty().endsWith("SidecarBridgeProvider") }
        val receiver = ours("receiver").single()
        listOf(provider, receiver).forEach { c ->
            assertEquals("false", c.attr("exported"), "${c.attr("name")} is not exported")
            assertEquals(null, c.attr("process"), "${c.attr("name")} runs in the app's main process")
        }
    }

    @Test
    fun `what Share hands to other apps goes through a provider of the sidecar, not exported, one file at a time`() {
        val provider = ours("provider").single { it.attr("name").orEmpty().endsWith("SidecarShareProvider") }
        assertEquals("false", provider.attr("exported"))
        assertEquals("true", provider.attr("grantUriPermissions"), "the chosen app reads the one file it is given")
        assertEquals(":dta", provider.attr("process"), "it serves files of the sidecar's own cache")
        assertTrue(provider.attr("authorities").orEmpty().startsWith("\${'$'}{applicationId}.") || provider.attr("authorities").orEmpty().contains("dta-sidecar-share"))
    }

    @Test
    fun `an app hides the launcher icon with one line and the shortcuts still open the sidecar`() {
        fun bool(dir: String, name: String) = File(res, "$dir/bools.xml").takeIf { it.exists() }?.readText()
            ?.let { Regex("""<bool name="$name">([^<]+)</bool>""").find(it)?.groupValues?.get(1) }
        assertEquals("@bool/dta_sidecar_launcher_shown", ours("activity-alias").single().attr("enabled"))
        assertEquals("true", bool("values", "dta_sidecar_launcher"), "the app's line overrides this one")
        assertEquals("false", bool("values", "dta_sidecar_launcher_shown"), "below Android 9 there is no icon")
        assertEquals("@bool/dta_sidecar_launcher", bool("values-v28", "dta_sidecar_launcher_shown"))
        // The shortcuts and the notification name the activity itself, not the alias an app may turn off.
        SidecarShortcuts.all.forEach { assertEquals("io.yamsergey.dta.sidecar.ui.MainActivity", SidecarShortcuts.target("com.example.app", it).className) }
    }

    @Test
    fun `every component is gated by the enable flag`() {
        val components = listOf("activity", "activity-alias", "provider", "receiver", "service").flatMap(::ours)
        assertTrue(components.size >= 6)
        components.filter { it.tagName != "activity-alias" }.forEach { assertEquals("@bool/dta_sidecar_enabled", it.attr("enabled"), "${it.attr("name")} is gated") }
    }

    @Test
    fun `the flag is true only from Android 9`() {
        fun flag(dir: String) = File(res, "$dir/bools.xml").takeIf { it.exists() }?.readText()?.let { Regex("""<bool name="dta_sidecar_enabled">(\w+)</bool>""").find(it)?.groupValues?.get(1) }
        assertEquals("false", flag("values"))
        assertEquals("true", flag("values-v28"))
        val others = res.listFiles().orEmpty().filter { it.name.startsWith("values") && it.name != "values" && it.name != "values-v28" }
            .filter { flag(it.name) != null }
        assertTrue(others.isEmpty(), "the flag is set in no other qualifier: $others")
    }
}
