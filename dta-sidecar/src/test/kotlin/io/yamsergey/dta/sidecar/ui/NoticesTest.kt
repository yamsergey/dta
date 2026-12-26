package io.yamsergey.dta.sidecar.ui

import kotlin.test.Test
import kotlin.test.assertEquals

/** The app runs several processes: the others are named (FR-080 edge case). */
class NoticesTest {
    @Test
    fun `the other processes are named, never the main one or the sidecar's own`() {
        val running = setOf("com.example.app", "com.example.app:dta", "com.example.app:sync", "com.example.app:push", "com.other.name")
        assertEquals(listOf(":push", ":sync", "com.other.name"), Notices.otherProcesses("com.example.app", running))
        assertEquals(emptyList(), Notices.otherProcesses("com.example.app", setOf("com.example.app", "com.example.app:dta")))
    }

    @Test
    fun `they are said where the answer comes from the main process, not for the app's files`() {
        assertEquals(listOf(Section.NETWORK, Section.VIEWMODELS, Section.LAYOUT), Section.entries.filter(Notices::fromMainProcess))
    }
}
