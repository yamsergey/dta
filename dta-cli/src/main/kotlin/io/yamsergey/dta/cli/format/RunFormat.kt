package io.yamsergey.dta.cli.format

import io.yamsergey.dta.inject.InjectionConfig
import io.yamsergey.dta.inject.InjectionOutcome
import io.yamsergey.dta.inject.SidecarOutcome
import io.yamsergey.dta.inject.ToolingOutcome
import io.yamsergey.dta.present.StatementKind
import io.yamsergey.dta.run.Phase
import io.yamsergey.dta.run.RunOutcome
import io.yamsergey.dta.run.RunProgress
import io.yamsergey.dta.run.RunResult
import io.yamsergey.dta.run.Step
import io.yamsergey.dta.run.StepName
import io.yamsergey.dta.run.StepOutcome
import io.yamsergey.dta.run.toJson
import java.util.Locale

/**
 * `dta run`'s output (the run contract): progress lines while it runs, a summary of every step
 * at the end, and on failure the cause, the next step and the log. JSON is the result document.
 */
class RunFormat(private val style: Style, private val sidekickVersion: String) {

    private val ok: String get() = style.paint(if (style.unicode) "✓" else "ok", null)
    private fun failed() = style.mark(StatementKind.FAILED, "failed")
    private fun caveat(word: String) = style.mark(StatementKind.DEGRADED, word)

    /** A progress line for the terminal, or null for what is not shown. */
    fun progress(event: RunProgress, verbose: Boolean): String? = when (event) {
        is RunProgress.StepStarted -> style.paint("${event.message}…", Style.Token.INK_MUTED)
        is RunProgress.PhaseStarted -> style.paint("  ${event.phase.name.lowercase()}…", Style.Token.INK_MUTED)
        is RunProgress.GradleLine -> if (verbose) style.paint(event.line, Style.Token.INK_MUTED) else null
        is RunProgress.StepDone -> null
    }

    fun summary(result: RunResult): String = buildList {
        result.device?.let { d ->
            val known = listOfNotNull(d.model, d.api?.let { "API $it" })
            add(row("Device", d.serial + if (known.isEmpty()) "" else known.joinToString(", ", " (", ")")))
        }
        if (result.module != null) add(row("Project", "${result.project}  module ${result.module}  variant ${result.variant}"))
        result.steps.forEach { step ->
            when (step.step) {
                StepName.RESOLVE -> if (step.outcome == StepOutcome.FAILED) add(row("Resolve", failed()))
                StepName.BUILD -> {
                    add(row("Build", "${mark(step)} ${seconds(step.ms)}" + (step.phases?.let { "  (" + phases(it) + ")" } ?: "")))
                    if (step.outcome == StepOutcome.OK) add(row("DTA", injection(result)))
                }
                StepName.LAUNCH -> add(row("Launch", "${mark(step)} " + (result.activity ?: "") + if (step.restarted == true) " (restarted)" else ""))
                StepName.CONNECT -> add(row("DTA", if (step.outcome == StepOutcome.OK) "$ok connected in ${seconds(step.ms)}" else "${failed()} not connected after ${seconds(step.ms)}"))
            }
        }
        result.failure?.let { f ->
            add("")
            add(if (result.outcome == RunOutcome.RAN_WITHOUT_DTA) caveat("without DTA") + " " + f.cause else f.cause)
            add("Next: " + f.next)
        }
        result.log?.let { add(row("Log", it)) }
    }.joinToString("\n")

    private fun row(label: String, value: String) = label.padEnd(9) + value

    private fun mark(step: Step) = if (step.outcome == StepOutcome.OK) ok else failed()

    private fun injection(result: RunResult): String {
        val injection = result.injection ?: return caveat("not reported")
        val sidekick = when (injection.outcome) {
            InjectionOutcome.INJECTED -> "$ok injected dta-sidekick $sidekickVersion"
            InjectionOutcome.PROJECT_PROVIDED -> "$ok dta-sidekick declared by the project"
            InjectionOutcome.OFF -> caveat("not added") + " (--no-inject)"
            InjectionOutcome.UNRESOLVED -> caveat("not added") + " (unresolved)"
            InjectionOutcome.UNSUPPORTED -> caveat("not added") + " (unsupported project)"
        }
        val tooling = injection.tooling?.let { t ->
            when (t.outcome) {
                ToolingOutcome.INJECTED -> " · Compose tooling data ${t.version ?: ""} added".replace("  ", " ")
                ToolingOutcome.UNRESOLVED -> " · Compose tooling data not added (${t.reason})"
                else -> ""
            }
        }.orEmpty()
        val sidecar = injection.sidecar?.let { c ->
            when (c.outcome) {
                SidecarOutcome.INJECTED -> " · dta-sidecar ${c.version ?: sidekickVersion} " + sidecarEntry(c.icon, result.device?.api)
                SidecarOutcome.PROJECT_PROVIDED -> " · dta-sidecar declared by the project"
                SidecarOutcome.UNRESOLVED -> " · dta-sidecar not added: could not resolve ${InjectionConfig.GROUP}:${InjectionConfig.SIDECAR_ARTIFACT}:$sidekickVersion (the build runs without it)"
                SidecarOutcome.OFF -> ""
            }
        }.orEmpty()
        return sidekick + tooling + sidecar
    }

    /** How the sidecar is reached on this device: below API 28 it is packaged but disabled (no icon, no shortcuts, no process). */
    private fun sidecarEntry(icon: Boolean?, api: Int?): String = when {
        api != null && api < SIDECAR_MIN_API -> "(in the build, but off on this device, ${android(api)}: it needs API $SIDECAR_MIN_API+)"
        icon == false -> "(no icon of its own: long-press the app's icon for Network, Data, Capture screen, Rules)"
        else -> "(the \"DTA\" icon)"
    }

    private fun android(api: Int): String = ANDROID_RELEASES[api]?.let { "Android $it (API $api)" } ?: "API $api"

    private fun phases(phases: Map<Phase, Long>) = phases.entries.joinToString(" · ") { "${it.key.name.lowercase()} ${seconds(it.value)}" }

    private fun seconds(ms: Long) = String.format(Locale.ROOT, "%.1f s", ms / 1000.0)

    companion object {
        private const val SIDECAR_MIN_API = 28
        private val ANDROID_RELEASES = mapOf(21 to "5.0", 22 to "5.1", 23 to "6.0", 24 to "7.0", 25 to "7.1", 26 to "8.0", 27 to "8.1")

        fun json(result: RunResult): String = result.toJson()
    }
}
