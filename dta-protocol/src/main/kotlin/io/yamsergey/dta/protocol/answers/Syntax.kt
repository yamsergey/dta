package io.yamsergey.dta.protocol.answers

import io.yamsergey.dta.protocol.ops.Catalog
import io.yamsergey.dta.protocol.ops.ClientKind

/**
 * The words an answer's statements use to say how to read on: an agent's tool and `name=value` parameters, or the command line's
 * `dta` commands and `--flags` (D-305). The statements are authored once, in the agent form (`layout.tree node=<id>`, `output=<file>`);
 * a producer of a statement asks its caller's syntax to put them in the words of the surface that asked, so a terminal never reads
 * a tool call.
 */
class Syntax private constructor(val cli: Boolean) {
    /** [text] in this syntax. */
    fun words(text: String): String = if (!cli) text else toCli(text)

    /** [answer] with every `how` and `note` text (a `note` names what was asked as `name=value`, which stays: only the commands in it change) of it in this syntax: the statements of an answer say how to read on in the words of whoever asked. */
    fun statements(answer: kotlinx.serialization.json.JsonElement): kotlinx.serialization.json.JsonElement {
        if (!cli) return answer
        return when (answer) {
            is kotlinx.serialization.json.JsonObject -> kotlinx.serialization.json.JsonObject(answer.mapValues { (k, v) ->
                if (k in STATEMENT_KEYS && v is kotlinx.serialization.json.JsonPrimitive && v.isString) kotlinx.serialization.json.JsonPrimitive(toCli(v.content, params = k != "note")) else statements(v)
            })
            is kotlinx.serialization.json.JsonArray -> kotlinx.serialization.json.JsonArray(answer.map(::statements))
            else -> answer
        }
    }

    private fun toCli(text: String, params: Boolean = true): String {
        var out = text
        // `layout.tree` -> `dta layout tree`, longest operation name first.
        for (op in OPS) out = out.replace(Regex("(?<![\\w.])" + Regex.escape(op.first) + "(?![\\w])"), op.second)
        // `offset=0`, `output=<file>`, `part=<part>` -> `--offset 0`, `--output <file>`, `--part <part>`
        if (!params) return out
        out = out.replace(Regex("\\b([a-z][A-Za-z]*)=(<[^>]+>|[^\\s,;)]+)")) { m ->
            if (m.groupValues[1].length > 1 && m.groupValues[1] in PARAMS) "--${kebab(m.groupValues[1])} ${m.groupValues[2]}" else m.value
        }
        return out
    }

    companion object {
        /** The keys of an answer that hold a statement in words. */
        private val STATEMENT_KEYS = setOf("how", "note", "decodeNote")

        val MCP = Syntax(false)
        val CLI = Syntax(true)
        fun of(kind: ClientKind?): Syntax = if (kind == ClientKind.CLI) CLI else MCP

        private fun kebab(name: String) = name.replace(Regex("([A-Z])")) { "-" + it.value.lowercase() }

        private val OPS: List<Pair<String, String>> by lazy {
            Catalog.all.flatMap { op -> val cmd = "dta " + op.cliPath.joinToString(" "); listOf(op.name to cmd, op.toolName to cmd) }.distinct().sortedByDescending { it.first.length }
        }
        private val PARAMS: Set<String> by lazy { Catalog.all.flatMap { op -> op.params.map { it.name } }.toSet() }
    }
}
