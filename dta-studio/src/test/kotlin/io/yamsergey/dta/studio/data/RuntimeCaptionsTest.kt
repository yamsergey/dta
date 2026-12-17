package io.yamsergey.dta.studio.data

import junit.framework.TestCase

/** Feature 075 FR-006/007/008: the words of the Runtime tab, the counts and the strip by section. */
class RuntimeCaptionsTest : TestCase() {
    fun `test the section is named Dependency injection`() {
        assertEquals("Dependency injection", RuntimeSection.DI.label)
        assertEquals(
            listOf("Activities", "Navigation", "ViewModels", "Functions", "Memory", "Threads", "Dependency injection"),
            RuntimeSection.entries.map { it.label },
        )
    }

    fun `test a count is none, a number, or nothing while unread`() {
        val c = RuntimeCounts(hosts = 0, viewModels = 2, functions = null)
        assertEquals("none", RuntimeCaptions.count(RuntimeSection.NAVIGATION, c))
        assertEquals("2", RuntimeCaptions.count(RuntimeSection.VIEWMODELS, c))
        assertEquals("", RuntimeCaptions.count(RuntimeSection.FUNCTIONS, c))
        assertEquals("", RuntimeCaptions.count(RuntimeSection.MEMORY, c))
    }

    fun `test the combo names the section with its count`() {
        assertEquals("ViewModels · 2", RuntimeCaptions.combo(RuntimeSection.VIEWMODELS, RuntimeCounts(viewModels = 2), null))
        assertEquals("Dependency injection", RuntimeCaptions.combo(RuntimeSection.DI, RuntimeCounts(), null))
        assertEquals("ViewModels › OrdersViewModel", RuntimeCaptions.combo(RuntimeSection.VIEWMODELS, RuntimeCounts(viewModels = 2), "OrdersViewModel"))
        assertEquals("Choose a section", RuntimeCaptions.combo(null, RuntimeCounts(), null))
    }

    fun `test each section's line says its numbers in the right number with the read time`() {
        assertEquals("2 ViewModels in 1 owner · read 10:58:12", RuntimeCaptions.viewModels(2, 1, "10:58:12"))
        assertEquals("1 ViewModel in 2 owners · read 10:58:12", RuntimeCaptions.viewModels(1, 2, "10:58:12"))
        assertEquals("1 ViewModel · read 10:58:12", RuntimeCaptions.viewModels(1, 0, "10:58:12"))
        assertEquals("1 navigation host · read 10:58:12", RuntimeCaptions.hosts(1, "10:58:12"))
        assertEquals("2 navigation hosts · read 10:58:12", RuntimeCaptions.hosts(2, "10:58:12"))
        assertEquals("1 function, 1 can be invoked · read 10:58:12", RuntimeCaptions.functions(1, 1, "10:58:12"))
        assertEquals("3 functions, 2 can be invoked · read 10:58:12", RuntimeCaptions.functions(3, 2, "10:58:12"))
    }

    fun `test empty sections say it once, in DTA's words`() {
        assertEquals("No ViewModels alive in the app.", RuntimeCaptions.noViewModels)
        assertEquals("No navigation host found in the app.", RuntimeCaptions.noHosts)
        assertEquals("No dependency graph found: DTA looked for Hilt, Dagger, Metro and Koin.", RuntimeCaptions.noGraph)
        assertEquals("The app registers no functions: add DtaState.function(\"name\") { … } (dta-state) for actions DTA can run.", RuntimeCaptions.noFunctions("the app registers no functions: add DtaState.function(\"name\") { … } (dta-state) for actions DTA can run"))
        assertEquals("The app registers no functions.", RuntimeCaptions.noFunctions(null))
        assertEquals("Select a section to see what the app holds.", RuntimeCaptions.choose)
    }

    fun `test the strip follows the section`() {
        fun shown(s: RuntimeSection?) = RuntimeCaptions.strip(s).map { it.second }
        assertEquals(listOf("Read again"), shown(null))
        assertEquals(listOf("Read again"), shown(RuntimeSection.VIEWMODELS))
        assertEquals(listOf("Read again", "Navigate…", "Back"), shown(RuntimeSection.NAVIGATION))
        assertEquals(listOf("Read again", "Invoke…"), shown(RuntimeSection.FUNCTIONS))
        assertEquals(listOf("Read again", "Copy all stacks", "Copy the selected stack"), shown(RuntimeSection.THREADS))
        assertEquals(listOf("Look again"), shown(RuntimeSection.DI))
        assertEquals(listOf("Read again"), shown(RuntimeSection.MEMORY))
        assertEquals(listOf("Read again"), shown(RuntimeSection.ACTIVITIES))
    }
}
