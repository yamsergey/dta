package io.yamsergey.dta.studio.settings

import com.intellij.openapi.options.Configurable
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.yamsergey.dta.studio.inject.InjectionSettings

/** Feature 056: Timeline off by default; Agents and Protobuf are pages under DTA's settings. */
class DtaSettingsTest : BasePlatformTestCase() {
    fun `test timeline is off by default and its flow follows the switch`() {
        val settings = InjectionSettings.get()
        val before = settings.timeline
        try {
            settings.loadState(InjectionSettings.Options())
            assertFalse(settings.timeline)
            settings.timeline = true
            assertTrue(settings.timelineFlow.value)
        } finally {
            settings.timeline = before
        }
    }

    fun `test the agents, network history and protobuf pages sit under DTA`() {
        val app = Configurable.APPLICATION_CONFIGURABLE.extensionList.filter { it.parentId == "io.yamsergey.dta.settings" }.map { it.id }
        val proj = Configurable.PROJECT_CONFIGURABLE.getExtensions(project).filter { it.parentId == "io.yamsergey.dta.settings" }.map { it.id }
        assertEquals(listOf("io.yamsergey.dta.settings.agents", "io.yamsergey.dta.settings.networkhistory"), app)
        assertEquals(listOf("io.yamsergey.dta.settings.protobuf"), proj)
    }

    fun `test the General page turns the timeline on`() {
        val settings = InjectionSettings.get()
        val before = settings.timeline
        try {
            settings.timeline = false
            val page = io.yamsergey.dta.studio.inject.InjectionConfigurable()
            val root = page.createComponent()!!
            fun boxes(c: java.awt.Component): List<javax.swing.JCheckBox> =
                (if (c is javax.swing.JCheckBox) listOf(c) else emptyList()) + ((c as? java.awt.Container)?.components?.flatMap(::boxes) ?: emptyList())
            val box = boxes(root).single { it.text.contains("Timeline: record") }
            assertFalse(box.isSelected)
            box.isSelected = true
            assertTrue(page.isModified)
            page.apply()
            assertTrue(settings.timeline)
            assertTrue(settings.timelineFlow.value)
            page.disposeUIResources()
        } finally {
            settings.timeline = before
        }
    }

    fun `test the sidecar checkbox sits under the injection one, is off by default and follows it`() {
        val settings = InjectionSettings.get()
        val before = settings.enabled to settings.sidecar
        try {
            settings.enabled = true
            settings.sidecar = false
            val page = io.yamsergey.dta.studio.inject.InjectionConfigurable()
            val root = page.createComponent()!!
            fun boxes(c: java.awt.Component): List<javax.swing.JCheckBox> =
                (if (c is javax.swing.JCheckBox) listOf(c) else emptyList()) + ((c as? java.awt.Container)?.components?.flatMap(::boxes) ?: emptyList())
            val all = boxes(root)
            val inject = all.single { it.text == "Add DTA to debug builds run from Android Studio" }
            val sidecar = all.single { it.text == "Also add the on-device screen (sidecar)" }
            assertTrue("directly after the injection checkbox", all.indexOf(sidecar) == all.indexOf(inject) + 1)
            assertFalse(sidecar.isSelected)
            assertTrue(sidecar.isEnabled)
            inject.isSelected = false
            assertFalse("disabled while the injection checkbox is off", sidecar.isEnabled)
            inject.isSelected = true
            assertTrue(sidecar.isEnabled)
            sidecar.isSelected = true
            assertTrue(page.isModified)
            page.apply()
            assertTrue(settings.sidecar)
            // The injected sidecar's icon is "DTA" (081 FR-070: only the app can name it "<App> · DTA").
            fun texts(c: java.awt.Component): List<String> =
                listOfNotNull((c as? javax.swing.JLabel)?.text, (c as? javax.swing.text.JTextComponent)?.text) +
                    ((c as? java.awt.Container)?.components?.flatMap(::texts) ?: emptyList())
            val comment = texts(root).single { "second icon" in it }
            assertTrue(comment, "\"DTA\"" in comment || "&quot;DTA&quot;" in comment)
            assertFalse(comment, "App" in comment)
            page.disposeUIResources()
        } finally {
            settings.enabled = before.first
            settings.sidecar = before.second
        }
    }
}
