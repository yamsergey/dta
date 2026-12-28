package io.yamsergey.dta.sidecar.link

import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import io.yamsergey.dta.protocol.network.InterventionRecord
import io.yamsergey.dta.protocol.network.ScriptHandler
import io.yamsergey.dta.protocol.network.ScriptOrigin
import io.yamsergey.dta.sidekick.network.script.StoredScript
import kotlin.test.Test
import kotlin.test.assertEquals

/** FR-033: rules read from the files of an app that does not answer keep their hit counts, as the recorded requests show them. */
class RecordedHitsTest {
    private val stored = listOf(
        StoredScript("a", "Delay", ScriptOrigin.RULE, true, "", 1_000),
        StoredScript("b", "Error", ScriptOrigin.RULE, true, "", 5_000),
    )

    private fun entry(run: String, n: Int, timeMs: Long, vararg records: InterventionRecord) =
        HttpEntry("$run:$n", run, timeMs, "okhttp3", method = "GET", url = "http://x/", state = HttpState.COMPLETE, interventions = records.toList())

    private fun hit(id: String, vararg handlers: ScriptHandler, error: String? = null) = InterventionRecord(id, handlers = handlers.toList(), error = error)

    @Test
    fun `the hits of the latest run are counted from what was recorded`() {
        val entries = listOf(
            entry("r100-1", 1, 2_000, hit("a", ScriptHandler.REQUEST)),
            entry("r200-2", 1, 6_000, hit("a", ScriptHandler.REQUEST), hit("b", ScriptHandler.REQUEST, ScriptHandler.RESPONSE)),
            entry("r200-2", 2, 7_000, hit("a", ScriptHandler.REQUEST), hit("b", error = "boom")),
            entry("r200-2", 3, 4_000, hit("b", ScriptHandler.REQUEST)),
        )
        val list = RecordedScriptsApi({ stored }, { entries.asSequence() }).list()
        assertEquals(listOf(2L, 2L), list.map { it.changes }, "the earlier run and what came before the script was installed do not count")
    }

    @Test
    fun `a latest run that recorded nothing has no hits`() {
        val entries = listOf(entry("r100-1", 1, 6_000, hit("a", ScriptHandler.REQUEST)))
        assertEquals(listOf(0L, 0L), RecordedScriptsApi({ stored }, { entries.asSequence() }, { "r200-2" }).list().map { it.changes })
    }

    @Test
    fun `nothing recorded is no hit`() {
        assertEquals(listOf(0L, 0L), RecordedScriptsApi({ stored }, { emptySequence() }).list().map { it.changes })
    }
}
