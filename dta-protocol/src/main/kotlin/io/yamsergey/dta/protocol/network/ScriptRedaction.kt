package io.yamsergey.dta.protocol.network

/**
 * A network script as an agent reads it (072: the same detection and mask form as network entries): a secret written in
 * its source, its name or a log line is masked. What the app stores and runs is the script as it was set.
 */
object ScriptRedaction {
    private val MASKED_VALUE = Regex("""\[redacted len=\d+ #""")

    // How code writes a credential, which free text does not: a whole literal ("Bearer x"), a header by name (h["Cookie"] = "x").
    private val SCHEME_LITERAL = Regex("""(["'`])(?:Bearer|Basic|Digest|Token)\s+([^"'`\\\s\[]+)\1""", RegexOption.IGNORE_CASE)
    private val NAMED_ASSIGNMENT = Regex("""\[\s*(["'])([^"'\]]+)\1\s*]\s*=\s*(["'`])([^"'`\\]+)\3""")

    /** True when [source] carries a mask: a script read back under redaction, which would run with the mask for the value. */
    fun carriesMask(source: String): Boolean = MASKED_VALUE.containsMatchIn(source)

    fun script(s: ScriptInfo, masked: MutableList<MaskedLocation>): ScriptInfo = s.copy(
        name = name(s.name, s.origin == ScriptOrigin.RULE, "script ${s.id} name", masked),
        source = s.source?.let { text(literals(it, "script ${s.id} source", masked), "script ${s.id} source", masked) },
    )

    /**
     * A script's name. A rule's ends in its target's path and query, which is read as a URL is, so the fingerprint of an
     * encoded value is the one the entries have.
     */
    internal fun name(value: String, rule: Boolean, place: String, masked: MutableList<MaskedLocation>): String {
        if (!rule) return text(value, place, masked)
        val (shown, found) = Redactor.url(value, place)
        masked += found
        return text(shown, place, masked)
    }

    fun line(l: ScriptLogLine, masked: MutableList<MaskedLocation>): ScriptLogLine = l.copy(message = text(l.message, "script log ${l.seq}", masked))

    private fun literals(source: String, place: String, masked: MutableList<MaskedLocation>): String {
        val schemes = SCHEME_LITERAL.replace(source) { m -> m.replaced(2, Redactor.hide(m.groupValues[2], "$place text credential", masked)) }
        return NAMED_ASSIGNMENT.replace(schemes) { m ->
            val value = m.groupValues[4]
            if (!Redactor.isSensitive(m.groupValues[2]) || Redactor.MASK_PREFIX in value) m.value
            else m.replaced(4, Redactor.hide(value, "$place text ${m.groupValues[2]}", masked))
        }
    }

    private fun MatchResult.replaced(group: Int, with: String): String {
        val at = groups[group]!!.range
        return value.replaceRange(at.first - range.first, at.last + 1 - range.first, with)
    }

    private fun text(value: String, place: String, masked: MutableList<MaskedLocation>): String {
        val (shown, found) = Redactor.text(value, place)
        masked += found
        return shown
    }
}
