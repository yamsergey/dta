package io.yamsergey.dta.studio.inject

import io.yamsergey.dta.inject.InjectionConfig
import io.yamsergey.dta.inject.InjectionReport
import io.yamsergey.dta.inject.ProjectInjection
import io.yamsergey.dta.inject.SidecarOutcome
import io.yamsergey.dta.present.context.ContextEvent
import io.yamsergey.dta.inject.InjectionOutcome as Reported
import io.yamsergey.dta.present.context.InjectionOutcome as Shown

/** What the context says about injection, from the switch and the last build's report (T044). */
object InjectionState {
    /**
     * [built]: a build finished since the plugin started, so a missing report means the build
     * did not run the init script. With several app projects, one that failed is shown, named.
     */
    fun of(enabled: Boolean, report: InjectionReport?, built: Boolean): ContextEvent.Injection {
        if (!enabled) return ContextEvent.Injection(Shown.OFF, null)
        if (report == null) return ContextEvent.Injection(if (built) Shown.NOT_RUN else null, null)
        val projects = report.projects
        val failed = projects.firstOrNull { it.outcome == Reported.UNRESOLVED || it.outcome == Reported.UNSUPPORTED }
        val shown = failed ?: projects.firstOrNull() ?: return ContextEvent.Injection(Shown.NOT_RUN, null)
        val own = shown.takeIf { it.outcome == Reported.PROJECT_PROVIDED && it.version != null }
        if (own != null) {
            val expected = own.expectedVersion
            val text = if (expected == null || expected == own.version) {
                "the project's own dta-sidekick ${own.version} is used"
            } else {
                "the project's own dta-sidekick ${own.version} is not the DTA release $expected — remove the explicit dta-sidekick " +
                    "dependency from the app's build so DTA adds the matching one, or update it to $expected; then rebuild"
            }
            val named = if (projects.size > 1) "${own.path}: $text" else text
            return ContextEvent.Injection(if (expected == null || expected == own.version) Shown.PROJECT_PROVIDED else Shown.PROJECT_VERSION_DIFFERS, named, sidecarOf(own, report.version))
        }
        val reason = shown.reason?.let { if (projects.size > 1) "${shown.path}: $it" else it }
        return ContextEvent.Injection(shown.outcome.shown(), reason, sidecarOf(shown, report.version))
    }

    /** 081: what became of the on-device screen for [project]; nothing when it was not asked for or never reported. */
    private fun sidecarOf(project: ProjectInjection, version: String): String? = project.sidecar?.let { s ->
        when (s.outcome) {
            SidecarOutcome.INJECTED -> s.version ?: version
            SidecarOutcome.PROJECT_PROVIDED -> "declared by the project"
            SidecarOutcome.UNRESOLVED -> "not added: could not resolve ${InjectionConfig.GROUP}:${InjectionConfig.SIDECAR_ARTIFACT}:$version (the build runs without it)"
            SidecarOutcome.OFF -> null
        }
    }

    private fun Reported.shown(): Shown = when (this) {
        Reported.INJECTED -> Shown.INJECTED
        Reported.PROJECT_PROVIDED -> Shown.PROJECT_PROVIDED
        Reported.UNRESOLVED -> Shown.UNRESOLVED
        Reported.UNSUPPORTED -> Shown.UNSUPPORTED
        // Only `dta run --no-inject` turns it off per build; for the IDE that is the switch.
        Reported.OFF -> Shown.OFF
    }
}
