package io.yamsergey.dta.protocol.answers

import io.yamsergey.dta.protocol.ops.ClientKind

/** 077 R11: the two forms of an answer; the connection's kind picks the default. */
object AnswerForm {
    const val CONCISE = "concise"
    const val DETAILED = "detailed"
    val ALL = listOf(CONCISE, DETAILED)

    /**
     * Agents over MCP get the overview; the command line (its `--json` stays the complete structured result, 008 FR-013)
     * and the plugin get everything. An unknown connection is treated as an agent, as redaction does (072).
     */
    fun defaultFor(kind: ClientKind?): String = when (kind) {
        ClientKind.IDE, ClientKind.CLI -> DETAILED
        ClientKind.MCP, ClientKind.MCP_HTTP, null -> CONCISE
    }
}
