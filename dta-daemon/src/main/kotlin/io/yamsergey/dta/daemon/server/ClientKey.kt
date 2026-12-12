package io.yamsergey.dta.daemon.server

import io.yamsergey.dta.protocol.ops.ClientKind

/**
 * Whose state a request reads and writes (077 R1, data-model "Client key"): the plugin and a stdio MCP client are their
 * connection; an MCP-HTTP request is its connection plus the agent session (one connection carries many agents); every
 * CLI command is one shared key, because each command is a separate process and an agent driving the CLI from a shell
 * opens ids across commands. Keys are never shown to agents.
 */
data class ClientKey(val kind: ClientKind, val connection: String?, val agentSession: String?) {
    companion object {
        /** An unknown kind (no hello yet) is treated as an agent over MCP, as redaction does (072). */
        fun of(kind: ClientKind?, connection: String, agentSession: String?): ClientKey = when (kind) {
            ClientKind.CLI -> ClientKey(ClientKind.CLI, null, null)
            ClientKind.MCP_HTTP -> ClientKey(ClientKind.MCP_HTTP, connection, agentSession)
            ClientKind.IDE -> ClientKey(ClientKind.IDE, connection, null)
            ClientKind.MCP, null -> ClientKey(ClientKind.MCP, connection, null)
        }
    }
}
