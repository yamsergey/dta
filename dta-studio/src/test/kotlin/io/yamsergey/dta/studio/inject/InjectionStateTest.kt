package io.yamsergey.dta.studio.inject

import io.yamsergey.dta.inject.InjectionOutcome
import io.yamsergey.dta.inject.InjectionReport
import io.yamsergey.dta.inject.ProjectInjection
import io.yamsergey.dta.inject.SidecarInjection
import io.yamsergey.dta.inject.SidecarOutcome
import kotlin.test.assertTrue
import io.yamsergey.dta.present.context.ContextEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import io.yamsergey.dta.present.context.InjectionOutcome as Shown

/** T044: what the context says about injection, from the switch and the last build's report. */
class InjectionStateTest {
    private fun report(vararg p: ProjectInjection) = InjectionReport("0.10.0", p.toList())

    @Test
    fun `off is off, whatever an old report says`() {
        assertEquals(ContextEvent.Injection(Shown.OFF, null), InjectionState.of(enabled = false, report = report(ProjectInjection(":app", InjectionOutcome.INJECTED)), built = true))
    }

    @Test
    fun `on, before any build, says nothing yet - after a build with no report, the script did not run`() {
        assertEquals(ContextEvent.Injection(null, null), InjectionState.of(enabled = true, report = null, built = false))
        assertEquals(ContextEvent.Injection(Shown.NOT_RUN, null), InjectionState.of(enabled = true, report = null, built = true))
    }

    @Test
    fun `one app project's outcome is the app's`() {
        val unresolved = report(ProjectInjection(":app", InjectionOutcome.UNRESOLVED, "Could not find x"))
        assertEquals(ContextEvent.Injection(Shown.UNRESOLVED, "Could not find x"), InjectionState.of(true, unresolved, built = true))
        assertEquals(Shown.PROJECT_PROVIDED, InjectionState.of(true, report(ProjectInjection(":app", InjectionOutcome.PROJECT_PROVIDED)), true).outcome)
    }

    @Test
    fun `a project's own sidekick says its version is used, and when it differs from the release DTA adds, says how to align`() {
        val same = InjectionState.of(true, report(ProjectInjection(":app", InjectionOutcome.PROJECT_PROVIDED, version = "0.10.0", expectedVersion = "0.10.0")), true)
        assertEquals(Shown.PROJECT_PROVIDED, same.outcome)
        assertTrue("0.10.0" in same.reason!! && "own" in same.reason!!, same.reason)
        val other = InjectionState.of(true, report(ProjectInjection(":app", InjectionOutcome.PROJECT_PROVIDED, version = "0.9.39-LOCAL.16", expectedVersion = "0.10.0")), true)
        assertEquals(Shown.PROJECT_VERSION_DIFFERS, other.outcome)
        assertTrue("0.9.39-LOCAL.16" in other.reason!! && "0.10.0" in other.reason!!, other.reason)
        assertTrue("remove the explicit dta-sidekick dependency" in other.reason!! && "then rebuild" in other.reason!!, other.reason)
        val unknown = InjectionState.of(true, report(ProjectInjection(":app", InjectionOutcome.PROJECT_PROVIDED)), true)
        assertEquals(Shown.PROJECT_PROVIDED, unknown.outcome)
    }

    @Test
    fun `with several app projects, a failure is shown with the project it belongs to`() {
        val mixed = report(ProjectInjection(":app", InjectionOutcome.INJECTED), ProjectInjection(":wear", InjectionOutcome.UNSUPPORTED, "boom"))
        assertEquals(ContextEvent.Injection(Shown.UNSUPPORTED, ":wear: boom"), InjectionState.of(true, mixed, built = true))
        val fine = report(ProjectInjection(":app", InjectionOutcome.INJECTED), ProjectInjection(":wear", InjectionOutcome.INJECTED))
        assertEquals(ContextEvent.Injection(Shown.INJECTED, null), InjectionState.of(true, fine, built = true))
    }

    private fun withSidecar(outcome: SidecarOutcome, version: String? = null, reason: String? = null) =
        InjectionState.of(true, report(ProjectInjection(":app", InjectionOutcome.INJECTED, sidecar = SidecarInjection(outcome, version, reason))), built = true)

    @Test
    fun `the sidecar's outcome is stated apart from the sidekick's`() {
        assertEquals("1.0.3", withSidecar(SidecarOutcome.INJECTED, "1.0.3").sidecar)
        assertEquals("declared by the project", withSidecar(SidecarOutcome.PROJECT_PROVIDED, "1.0.1").sidecar)
        assertEquals("not added: could not resolve io.github.yamsergey:dta-sidecar:0.10.0 (the build runs without it)", withSidecar(SidecarOutcome.UNRESOLVED, reason = "Could not find x").sidecar)
        assertEquals(Shown.INJECTED, withSidecar(SidecarOutcome.UNRESOLVED, reason = "x").outcome, "the sidekick's outcome stands")
    }

    @Test
    fun `no sidecar to state when it was not asked for, was never reported, or the switch is off`() {
        assertEquals(null, withSidecar(SidecarOutcome.OFF).sidecar)
        assertEquals(null, InjectionState.of(true, report(ProjectInjection(":app", InjectionOutcome.INJECTED)), built = true).sidecar)
        assertEquals(null, InjectionState.of(false, report(ProjectInjection(":app", InjectionOutcome.INJECTED, sidecar = SidecarInjection(SidecarOutcome.INJECTED, "1.0.3"))), built = true).sidecar)
    }
}
