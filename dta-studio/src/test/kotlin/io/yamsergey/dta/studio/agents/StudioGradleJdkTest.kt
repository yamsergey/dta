package io.yamsergey.dta.studio.agents

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** D-304: the project an agent runs is the IDE's open project, whatever the spelling of its path. */
class StudioGradleJdkTest {
    @Test
    fun `the same folder through a link or a trailing separator is the same project, another is not`() {
        val dir = Files.createTempDirectory("dta-proj").toFile()
        val link = Files.createSymbolicLink(java.io.File(dir.parentFile, dir.name + "-link").toPath(), dir.toPath()).toFile()
        assertTrue(StudioGradleJdk.same(dir.path, link.path))
        assertTrue(StudioGradleJdk.same(dir.path, dir.path + "/"))
        assertFalse(StudioGradleJdk.same(dir.path, dir.parent))
        assertFalse(StudioGradleJdk.same(null, dir.path))
    }
}
