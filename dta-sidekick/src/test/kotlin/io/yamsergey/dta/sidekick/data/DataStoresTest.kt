package io.yamsergey.dta.sidekick.data

import io.yamsergey.dta.protocol.data.Access
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A DataStore the app has opened and not written yet exists: it is listed and read, not reported as absent. */
class DataStoresTest {
    /** What the finder of a live DataStore's file looks for: the function that names it. */
    private class FakeStore(@Suppress("unused") val produceFile: () -> File)

    private val filesDir = Files.createTempDirectory("files").toFile()
    private val file = File(filesDir, "datastore/settings.preferences_pb")

    private fun stores(vararg live: Any) = DataStores(filesDir) { live.toList() }

    @Test
    fun `a DataStore the app has open with no file yet is listed and says so`() {
        val store = stores(FakeStore { file }).list().single()
        assertEquals("datastore:settings.preferences_pb", store.id)
        assertEquals(Access.LIVE, store.access)
        assertNull(store.sizeBytes)
        assertNull(store.entries)
        assertTrue(store.accessNote.startsWith("no file yet"), store.accessNote)
    }

    @Test
    fun `its keys read as none`() {
        val content = stores(FakeStore { file }).readPrefs("datastore:settings.preferences_pb")
        assertEquals(emptyList(), content.entries)
        assertEquals(Access.LIVE, content.access)
    }

    @Test
    fun `a DataStore the app keeps elsewhere and one it has not opened are not listed`() {
        assertEquals(emptyList(), stores(FakeStore { File(filesDir, "other/x.preferences_pb") }).list())
        assertEquals(emptyList(), stores().list())
    }
}
