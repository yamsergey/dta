package io.yamsergey.dta.inject

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** T039: the rendered init script; what it does in a real build is InjectionE2eTest's (harness). */
class InitScriptTest {
    private val release = InitScript.render(InjectionConfig("0.10.0"))
    private val snapshot = InitScript.render(InjectionConfig("0.10.0-SNAPSHOT"))

    @Test
    fun `a release version resolves from Maven Central only`() {
        assertTrue("mavenCentral()" in release)
        assertTrue("io.github.yamsergey:dta-sidekick" in release && "'0.10.0'" in release, release)
        assertFalse("maven-snapshots" in release || "mavenLocal()" in release || "cacheChangingModulesFor" in release, release)
    }

    @Test
    fun `a snapshot adds the snapshot repository and mavenLocal, and never caches the changing module`() {
        assertTrue("https://central.sonatype.com/repository/maven-snapshots/" in snapshot)
        assertTrue("mavenLocal()" in snapshot)
        assertTrue("cacheChangingModulesFor(0, 'seconds')" in snapshot)
    }

    @Test
    fun `a snapshot built on this machine wins over the published one - mavenLocal first`() {
        for (block in listOf(snapshot.substringAfter("beforeSettings").substringBefore("allprojects"), snapshot.substringAfter("def dtaSnapshotRepositories"))) {
            assertTrue(block.indexOf("mavenLocal()") in 0 until block.indexOf("maven-snapshots"), block)
        }
    }

    @Test
    fun `a snapshot adds project-level repositories only to a project that declares its own`() {
        // In PREFER_PROJECT mode a project that declares any repository ignores the settings'
        // ones: adding ours to a project with none would hide google() and mavenCentral() from it.
        assertTrue("if (needed && !project.repositories.isEmpty())" in snapshot, snapshot)
    }

    @Test
    fun `the plugin's own version names the coordinate - an EAP build's run number is dropped`() {
        assertEquals("0.10.0-SNAPSHOT", InjectionConfig.forRelease("0.10.0-SNAPSHOT.42").version)
        assertEquals("0.10.0", InjectionConfig.forRelease("0.10.0").version)
        assertTrue(InjectionConfig("0.10.0-SNAPSHOT").snapshot)
    }

    @Test
    fun `every debuggable build type, never another, only Android apps`() {
        assertTrue("buildTypes.matching { it.debuggable }" in release, release)
        assertTrue("bt.name + 'Implementation'" in release, release)
        val adds = Regex("""dependencies\.add\(([^,]+),""").findAll(release).map { it.groupValues[1] }.toSet()
        assertEquals(setOf("bt.name + 'Implementation'"), adds, "dependencies are only ever added to debuggable build types")
        assertFalse("releaseImplementation" in release)
        assertTrue("withPlugin('com.android.application')" in release)
        assertFalse("com.android.library" in release, "libraries do not need the sidekick")
    }

    @Test
    fun `variants and application ids are reported`() {
        assertTrue("onVariants" in release && "applicationId" in release && "debuggable" in release, release)
    }

    @Test
    fun `Compose tooling data is added versionless, probed first, and can be turned off`() {
        assertTrue("androidx.compose.ui:ui-tooling-data" in release)
        assertTrue("projectProperties['dta.inject.tooling']" in release)
        listOf("'injected'", "'project-provided'", "'not-applicable'", "'unresolved'", "'off'").forEach { assertTrue(it in release, it) }
        assertTrue("ExternalModuleDependency" in release, "the probe resolves the app's declared external dependencies, never its own configurations")
    }

    @Test
    fun `run mode reads the request, registers dtaRun and writes the report from its action`() {
        assertTrue("projectProperties['dta.run.request']" in release)
        assertTrue("tasks.register('dtaRun')" in release)
        assertTrue("doLast" in release)
        listOf("'selected'", "'no-app-module'", "'module-required'", "'module-not-found'", "'variant-required'", "'variant-not-found'", "'not-debuggable'")
            .forEach { assertTrue(it in release, it) }
    }

    @Test
    fun `the new properties have fixed names`() {
        val config = InjectionConfig("0.10.0")
        assertEquals("dta.inject.tooling", config.toolingProperty)
        assertEquals("dta.run.request", config.runProperty)
    }

    @Test
    fun `a project that declares DTA itself is left alone`() {
        assertTrue("project-provided" in release)
        assertTrue("version: declared" in release && "expectedVersion:" in release, "the report names the declared version and the one DTA adds")
    }

    @Test
    fun `the sidekick is resolved leniently before it is added, and nothing can fail the build`() {
        assertTrue("detachedConfiguration" in release && "UnresolvedDependencyResult" in release)
        assertTrue("'unresolved'" in release && "'unsupported'" in release)
        assertTrue("catch (Throwable" in release)
        // Every project action is guarded: the callbacks' bodies each start with a try.
        Regex("""(beforeSettings|projectsEvaluated|afterEvaluate) \{[^\n]*\n\s*try \{""").findAll(release).count().let {
            assertEquals(3, it, release)
        }
    }

    @Test
    fun `the report goes where the report property says`() {
        assertEquals("dta.inject.report", InjectionConfig("0.10.0").reportProperty)
        assertTrue("projectProperties['dta.inject.report']" in release)
    }

    @Test
    fun `a version that could break out of the script is refused`() {
        kotlin.test.assertFailsWith<IllegalArgumentException> { InjectionConfig("1.0'; evil()") }
    }

    // --- the sidecar option (081 FR-015, injection contract) ---

    @Test
    fun `the sidecar has its own coordinate, property and resolution`() {
        val config = InjectionConfig("0.10.0")
        assertEquals("io.github.yamsergey:dta-sidecar:0.10.0", config.sidecarCoordinate)
        assertEquals("dta.inject.sidecar", config.sidecarProperty)
        assertTrue("def dtaSidecarCoordinate = 'io.github.yamsergey:dta-sidecar:0.10.0'" in release, release)
        assertTrue("projectProperties['dta.inject.sidecar'] == 'true'" in release, "the IDE's switch")
        assertTrue("dtaRunData.sidecar == true" in release, "dta run's switch, in the run request")
    }

    @Test
    fun `the sidecar goes only where the sidekick goes - debuggable build types of applications - and is off unless asked`() {
        val adds = Regex("""dependencies\.add\(([^,]+),""").findAll(release).map { it.groupValues[1] }.toSet()
        assertEquals(setOf("bt.name + 'Implementation'"), adds, "the sidecar adds nothing to another configuration")
        assertTrue("dtaSidecarOn && dtaSidekickOn" in release || "sidekickOn && sidecarOn" in release, "without the sidekick there is no sidecar")
        assertTrue("if (!on) return [outcome: 'off'" in release, release)
    }

    @Test
    fun `a sidecar that cannot be resolved is skipped with its cause, a declared one is left alone`() {
        val block = release.substringAfter("def dtaInjectSidecar")
        assertTrue("detachedConfiguration" in block && "UnresolvedDependencyResult" in block, block)
        assertTrue("'unresolved'" in block && "'project-provided'" in block && "'injected'" in block && "'off'" in block, block)
        assertTrue("d.name == '${InjectionConfig.SIDECAR_ARTIFACT}'" in block, "a project's own dta-sidecar")
        assertTrue("catch (Throwable" in block, "the build never fails for it")
    }

    @Test
    fun `the report carries the sidecar apart from the sidekick`() {
        assertTrue("sidecar: o.sidecar" in release, release)
    }

    @Test
    fun `a snapshot sidecar resolves like the snapshot sidekick`() {
        assertTrue("def dtaSidecarCoordinate = 'io.github.yamsergey:dta-sidecar:0.10.0-SNAPSHOT'" in snapshot)
        assertTrue("cacheChangingModulesFor" in snapshot.substringAfter("def dtaInjectSidecar") || "cacheChangingModulesFor" in snapshot)
    }
}
