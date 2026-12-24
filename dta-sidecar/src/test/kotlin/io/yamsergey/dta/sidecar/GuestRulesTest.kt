package io.yamsergey.dta.sidecar

import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The sidecar is a guest (FR-002, decided 2026-12-24): while one of its screens is visible it keeps the app's main process
 * from being frozen by binding to one empty service; it never starts, never runs in the foreground, holds no wake lock.
 * What binds is only the lifecycle helper, in onStart and not before; nothing else in the sidecar starts or binds a service.
 */
class GuestRulesTest {
    private val ns = "http://schemas.android.com/apk/res/android"
    private val manifest: Element = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        .newDocumentBuilder().parse(File(System.getProperty("dta.sidecar.manifest"))).documentElement
    private val classes = File(System.getProperty("dta.sidecar.classes"))

    private fun Element.attr(name: String): String? = getAttributeNS(ns, name).takeIf { it.isNotEmpty() }
    private fun list(tag: String): List<Element> = (0 until manifest.getElementsByTagName(tag).length).map { manifest.getElementsByTagName(tag).item(it) as Element }

    @Test
    fun `exactly one service, empty, in the main process, not exported`() {
        val ours = list("service").filter { it.attr("name").orEmpty().startsWith("io.yamsergey.dta.sidecar.") }
        val keep = ours.single()
        assertEquals("io.yamsergey.dta.sidecar.bridge.SidecarKeepAlive", keep.attr("name"))
        assertEquals("false", keep.attr("exported"))
        assertEquals(null, keep.attr("process"), "it runs in the app's main process: that is what it keeps unfrozen")
        assertEquals("@bool/dta_sidecar_enabled", keep.attr("enabled"))
        assertEquals(null, keep.attr("foregroundServiceType"))
    }

    @Test
    fun `no foreground service and no wake lock permission`() {
        val permissions = (list("uses-permission") + list("uses-permission-sdk-23")).mapNotNull { it.attr("name") }
        assertTrue(permissions.none { "FOREGROUND_SERVICE" in it || "WAKE_LOCK" in it }, permissions.toString())
    }

    @Test
    fun `activities are in the sidecar's own process and task`() {
        list("activity").filter { it.attr("name").orEmpty().startsWith("io.yamsergey.dta.sidecar.") }.forEach {
            assertEquals(":dta", it.attr("process"))
            assertTrue(!it.attr("taskAffinity").isNullOrBlank())
        }
    }

    /** The class files that mention [call] (its name sits in the constant pool). */
    private fun mentioning(call: String): List<String> = classes.walkTopDown().filter { it.isFile && it.extension == "class" }
        .filter { String(it.readBytes(), Charsets.ISO_8859_1).contains(call) }.map { it.relativeTo(classes).path.removeSuffix(".class") }.sorted().toList()

    @Test
    fun `bindService is called by the lifecycle helper only`() {
        val callers = mentioning("bindService").filter { !it.contains("KeepAlive") || it.contains("SidecarKeepAlive") }
        assertEquals(listOf("io/yamsergey/dta/sidecar/link/KeepAliveBinding"), callers, "bindService outside the helper: $callers")
    }

    @Test
    fun `nothing starts a service or runs in the foreground`() {
        listOf("startService", "startForegroundService", "startForeground", "newWakeLock").forEach { call ->
            assertEquals(emptyList(), mentioning(call), "$call is called")
        }
    }

    @Test
    fun `the keep-alive service does nothing but hand out a binder`() {
        val service = File(classes, "io/yamsergey/dta/sidecar/bridge/SidecarKeepAlive.class")
        assertTrue(service.isFile, "the service exists")
        val text = String(service.readBytes(), Charsets.ISO_8859_1)
        listOf("startForeground", "Notification", "Thread", "Executor", "WakeLock", "onStartCommand").forEach { assertTrue(!text.contains(it), "the service mentions $it") }
    }
}
