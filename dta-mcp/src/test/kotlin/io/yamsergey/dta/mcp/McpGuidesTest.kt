package io.yamsergey.dta.mcp

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * D-019: the scripting guide (the skill's scripting.md, served over MCP) states the pitfalls the
 * specs define, in prose, so a recipe's code cannot stand in for them.
 */
class McpGuidesTest {

    private val prose = McpGuides.all.single { it.uri == McpGuides.SCRIPT_API_URI }.text
        .replace(Regex("```.*?```", RegexOption.DOT_MATCHES_ALL), "").lowercase()

    @Test
    fun `the scripting guide states the pitfalls`() {
        val pitfalls = mapOf(
            "set with an id replaces that script in place, without one it adds a script (081, protocol 4)" to Regex("""with `id` it replaces that script in place"""),
            "scripts run in list order and each sees the previous result (081)" to Regex("""list order[^.\n]*previous one's result"""),
            "scripts persist across app restarts until removed (FR-004)" to Regex("""persists? across (app )?restarts?"""),
            "sleep blocks the thread that made the call (005 Assumptions)" to Regex("""sleep[^.\n]*\bblocks? the (calling|app's|request's|caller's|issuing)? ?thread"""),
            "calls in flight keep the script they started with (FR-015)" to Regex("""in[- ]flight[^.\n]*(keep|finish)"""),
            "a mocked request never goes on the wire (005 edge cases)" to Regex("""without the network|never (reaches|goes to) the server"""),
        )
        assertEquals(emptyList(), pitfalls.filterValues { !it.containsMatchIn(prose) }.keys.toList())
    }
}
