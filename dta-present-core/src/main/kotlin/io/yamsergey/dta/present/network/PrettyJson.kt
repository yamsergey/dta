package io.yamsergey.dta.present.network

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/** Re-indents JSON text; null when it is not JSON (then it stays raw). */
object PrettyJson {
    private val pretty = Json { prettyPrint = true; prettyPrintIndent = "  " }

    fun format(text: String): String? {
        // Only documents: a bare word would otherwise parse as a literal.
        val start = text.trimStart().firstOrNull()
        if (start != '{' && start != '[') return null
        return runCatching { pretty.encodeToString(JsonElement.serializer(), Json.parseToJsonElement(text)) }.getOrNull()
    }
}
