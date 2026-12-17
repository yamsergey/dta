package io.yamsergey.dta.protocol.answers

import io.yamsergey.dta.protocol.ops.Catalog
import io.yamsergey.dta.protocol.ops.ClientKind

/**
 * The words a statement uses to say how to read on, in the syntax of the surface that asked (D-305): an agent's tool and `name=value`
 * parameters, or the command line's `dta` command, its positional arguments and `--flags`. Every statement is worded where it is made,
 * from the operation and its parameters as the catalog declares them (command path, positional or not, flag name): no sentence is
 * rewritten afterwards. A command line command is in backticks, so that it can be told from the words around it and checked against
 * the real parser.
 */
class Syntax private constructor(val cli: Boolean) {
    /** The operation as the caller names it: the tool, or `dta …`. */
    fun op(op: String): String = if (cli) "`${path(op)}`" else op

    /** The flag or parameter [name] with [value] for [op]: `offset=50`, `--offset 50`, or for a positional parameter of the command line the value itself. */
    fun flag(op: String, name: String, value: String): String {
        if (!cli) return "$name=$value"
        val p = Catalog.find(op)?.params?.firstOrNull { it.name == name }
        // A switch of the command line (`--subclasses`) takes no value to turn it on.
        if (p?.type == io.yamsergey.dta.protocol.ops.ParamType.BOOLEAN && value == "true") return "--${p.cliName ?: kebab(name)}"
        return if (p?.positional == true) value else "--${p?.cliName ?: kebab(name)} $value"
    }

    /** The whole call: the tool and its parameters, or the command with its positional arguments first, then its flags, in the order [args] gives. */
    fun command(op: String, vararg args: Pair<String, String>): String {
        if (!cli) return Catalog.find(op)?.toolName.orEmpty().ifEmpty { op } + args.joinToString("") { " ${it.first}=${it.second}" }
        val params = Catalog.find(op)?.params.orEmpty()
        val positional = params.filter { it.positional }.mapNotNull { p -> args.firstOrNull { it.first == p.name }?.second }
        val flags = args.filter { a -> params.none { it.name == a.first && it.positional } }.joinToString("") { " " + flag(op, it.first, it.second) }
        return "`${path(op)}${positional.joinToString("") { " $it" }}$flags`"
    }

    /** `output=<file>` or `--output <file>`. */
    val file: String get() = if (cli) "--output <file>" else "output=<file>"

    private fun path(op: String) = "dta " + (Catalog.find(op)?.cliPath ?: op.split('.')).joinToString(" ")

    companion object {
        val MCP = Syntax(false)
        val CLI = Syntax(true)
        fun of(kind: ClientKind?): Syntax = if (kind == ClientKind.CLI) CLI else MCP
        private fun kebab(name: String) = name.replace(Regex("([A-Z])")) { "-" + it.value.lowercase() }

        /** The commands (backticked `dta …`) a text names. */
        fun commands(text: String): List<String> = Regex("`(dta [^`]+)`").findAll(text).map { it.groupValues[1] }.toList()
    }
}
