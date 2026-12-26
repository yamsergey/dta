package io.yamsergey.dta.sidecar.settings

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The sidecar's few settings: defaults, kept across starts, a damaged file starts over. */
class SettingsTest {
    private val dir: File = Files.createTempDirectory("dta-settings").toFile()
    private val file = File(dir, "dta/sidecar/settings.json")

    @AfterTest fun clean() { dir.deleteRecursively() }

    @Test
    fun `the notification is on and what is shared is as it was sent until the person says otherwise`() {
        val s = SidecarSettings(file)
        assertTrue(s.notificationOn)
        assertFalse(s.maskSecretsInShare)
        assertEquals(JsonMode.FORMATTED, s.jsonMode)
    }

    @Test
    fun `a change is kept for the next start`() {
        SidecarSettings(file).apply { notificationOn = false; maskSecretsInShare = true; jsonMode = JsonMode.GRAPH }
        val again = SidecarSettings(file)
        assertFalse(again.notificationOn)
        assertTrue(again.maskSecretsInShare)
        assertEquals(JsonMode.GRAPH, again.jsonMode)
        assertFalse(File(file.parentFile, "settings.json.tmp").exists(), "the temporary file is gone")
    }

    @Test
    fun `a damaged file starts over with the defaults`() {
        file.parentFile.mkdirs()
        file.writeText("{not json")
        val s = SidecarSettings(file)
        assertTrue(s.notificationOn)
        s.notificationOn = false
        assertFalse(SidecarSettings(file).notificationOn)
    }

    @Test
    fun `the process of the app reads the current file, not a copy from its start`() {
        val reader = SidecarSettings.fresh(file)
        assertTrue(reader.notificationOn)
        SidecarSettings(file).notificationOn = false
        assertFalse(SidecarSettings.fresh(file).notificationOn)
    }

    @Test
    fun `two writers do not undo each other`() {
        val sidecar = SidecarSettings(file)
        val app = SidecarSettings(file)
        app.notificationOn = false
        sidecar.maskSecretsInShare = true
        val read = SidecarSettings(file)
        assertFalse(read.notificationOn, "the app's change survived the sidecar's later write")
        assertTrue(read.maskSecretsInShare)
    }

    @Test
    fun `the saved filters turned off on this phone are kept, apart from the other settings`() {
        val s = SidecarSettings(file)
        assertEquals(emptySet(), s.savedFiltersOff)
        s.savedFiltersOff = setOf("-host:telemetry.example.test")
        s.notificationOn = false
        val again = SidecarSettings(file)
        assertEquals(setOf("-host:telemetry.example.test"), again.savedFiltersOff)
        assertFalse(again.notificationOn)
        again.savedFiltersOff = emptySet()
        assertEquals(emptySet(), SidecarSettings(file).savedFiltersOff)
        assertFalse(SidecarSettings(file).notificationOn, "changing one does not undo another")
    }
}
