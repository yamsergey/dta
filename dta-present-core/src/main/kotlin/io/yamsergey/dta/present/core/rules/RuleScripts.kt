package io.yamsergey.dta.present.core.rules

import io.yamsergey.dta.protocol.network.Redactor
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Rule presets as script text and back (feature 081, rule-scripts contract): a script starts with one
 * `// dta-rule {json}` header the sidecar and the plugin read back; the body is generated from the same rule.
 * Round trip: `parse(generate(rule)) == rule`. A source without a valid header is a user script.
 */
object RuleScripts {
    /** A timeout holds the call at least this long: well past any usual client timeout, so the client's own timer ends it. */
    const val HOLD_MS = 60_000L

    const val HEADER = "// dta-rule "
    private const val VERSION = 1
    private val HEADER_LINE = Regex("""^\s*//\s*dta-rule\s+(\{.*\})\s*$""")

    fun generate(rule: Rule): String = buildString {
        append(HEADER).append(header(rule)).append('\n')
        // Offline acts on everything: no target check, so no match function either.
        if (rule.action != RuleAction.Offline) append("function match(req){ return ").append(condition(rule.target)).append("; }\n")
        body(rule).forEach { append(it).append('\n') }
    }

    /** The rule a script's source describes (its first non-blank line is the header); null when there is no valid header. */
    fun parse(source: String?): Rule? {
        val line = source?.lineSequence()?.firstOrNull { it.isNotBlank() } ?: return null
        val json = HEADER_LINE.find(line)?.groupValues?.get(1) ?: return null
        return try {
            val o = Json.parseToJsonElement(json).jsonObject
            if (o["v"]?.let { (it as? JsonPrimitive)?.intOrNull } != VERSION) return null
            val t = o["target"]?.jsonObject ?: return null
            val kind = TargetKind.entries.firstOrNull { it.wire == t.str("kind") } ?: return null
            val target = RuleTarget(kind, t.str("value") ?: return null, t.str("method"))
            val duration = RuleDuration.entries.firstOrNull { it.wire == o.str("duration") } ?: return null
            Rule(target, action(o["action"]?.jsonObject ?: return null) ?: return null, duration)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * The script's name: "Delay 1.5 s · /weather/places"; secrets of the URL are masked (never in the source). The mask
     * says no fingerprint: the name is stored as it is and read on the phone and on the computer, whose fingerprint keys
     * differ (the computer's never leaves it, 072 FR-007), so a stored one would contradict the computer's.
     */
    fun name(rule: Rule): String = actionText(rule.action).replaceFirstChar { it.uppercase() } + " · " + where(rule.target).replace(FINGERPRINT, "")

    private val FINGERPRINT = Regex(" #[0-9a-f]{${io.yamsergey.dta.protocol.network.FingerprintKey.FINGERPRINT_CHARS}}")

    /** "GET /weather/places → delay 1.5 s · until turned off": what a rule row says. */
    fun line(rule: Rule): String =
        "${targetText(rule.target)} → ${actionText(rule.action)}" + (" · " + durationText(rule.duration))

    fun durationText(d: RuleDuration): String = if (d == RuleDuration.NEXT_REQUEST) "next request" else "until turned off"

    /** What the rule does, as it is said in descriptions and rows ("delay 1.5 s", "error 503"). */
    fun actionText(action: RuleAction): String = when (action) {
        is RuleAction.Delay -> "delay ${seconds(action.ms)}"
        is RuleAction.Slow -> "slow network ${action.bytesPerSecond / 1024} KB/s"
        is RuleAction.Error -> "error ${action.status}"
        is RuleAction.Fail -> if (action.mode == FailMode.TIMEOUT) "timeout after ${seconds(maxOf(action.ms, HOLD_MS))}" else "connection dropped"
        RuleAction.Offline -> "offline"
        is RuleAction.DelayMessages -> "messages delayed ${seconds(action.ms)}"
        is RuleAction.PauseStream -> "stream paused ${seconds(action.ms)}"
        RuleAction.DropConnection -> "connection dropped"
    }

    /** "GET /weather/places", "host api.test": the target with secrets of the URL masked. */
    fun targetText(t: RuleTarget): String = when (t.kind) {
        TargetKind.HOST -> "host " + hostOf(t.value)
        TargetKind.PATH_ANY_QUERY -> listOfNotNull(t.method, pathOf(t.value).substringBefore('?')).joinToString(" ")
        TargetKind.EXACT_URL -> listOfNotNull(t.method, pathOf(maskedUrl(t.value))).joinToString(" ")
    }

    private fun where(t: RuleTarget): String = when (t.kind) {
        TargetKind.HOST -> hostOf(t.value)
        TargetKind.PATH_ANY_QUERY -> pathOf(t.value).substringBefore('?')
        TargetKind.EXACT_URL -> pathOf(maskedUrl(t.value))
    }

    private fun maskedUrl(url: String): String = Redactor.url(url, "rule").first

    private fun hostOf(url: String): String = url.substringAfter("://", url).substringBefore('/').substringBefore('?')

    /** Path and query of [url] ("/a/b?x=1"); a URL without a path is "/". */
    private fun pathOf(url: String): String {
        val rest = url.substringAfter("://", url)
        return if (rest.startsWith("/")) rest else "/" + rest.substringAfter('/', "")
    }

    private fun seconds(ms: Long): String = if (ms % 1000 == 0L) "${ms / 1000} s" else "${ms / 100 / 10.0} s"

    private fun header(rule: Rule): String = buildJsonObject {
        put("v", VERSION)
        put("target", buildJsonObject {
            put("kind", rule.target.kind.wire)
            rule.target.method?.let { put("method", it) }
            put("value", rule.target.value)
        })
        put("action", actionJson(rule.action))
        put("duration", rule.duration.wire)
    }.toString()

    private fun actionJson(a: RuleAction): JsonObject = buildJsonObject {
        when (a) {
            is RuleAction.Delay -> { put("kind", "delay"); put("ms", a.ms) }
            is RuleAction.Slow -> { put("kind", "slow"); put("bytesPerSecond", a.bytesPerSecond) }
            is RuleAction.Error -> { put("kind", "error"); put("status", a.status); put("contentType", a.contentType); put("body", a.body) }
            is RuleAction.Fail -> { put("kind", "fail"); put("mode", a.mode.wire); if (a.mode == FailMode.TIMEOUT) put("ms", a.ms) }
            RuleAction.Offline -> put("kind", "offline")
            is RuleAction.DelayMessages -> { put("kind", "delayMessages"); put("ms", a.ms) }
            is RuleAction.PauseStream -> { put("kind", "pauseStream"); put("ms", a.ms) }
            RuleAction.DropConnection -> put("kind", "dropConnection")
        }
    }

    private fun action(a: JsonObject): RuleAction? = when (a.str("kind")) {
        "delay" -> a.long("ms")?.let { RuleAction.Delay(it) }
        "slow" -> a.long("bytesPerSecond")?.let { RuleAction.Slow(it) }
        "error" -> a["status"]?.let { (it as? JsonPrimitive)?.intOrNull }?.let { status ->
            val defaults = RuleAction.Error(status)
            RuleAction.Error(status, a.str("contentType") ?: defaults.contentType, a.str("body") ?: defaults.body)
        }
        "fail" -> when (a.str("mode")) {
            "dropped" -> RuleAction.Fail(FailMode.DROPPED)
            "timeout" -> RuleAction.Fail(FailMode.TIMEOUT, a.long("ms") ?: HOLD_MS)
            else -> null
        }
        "offline" -> RuleAction.Offline
        "delayMessages" -> a.long("ms")?.let { RuleAction.DelayMessages(it) }
        "pauseStream" -> a.long("ms")?.let { RuleAction.PauseStream(it) }
        "dropConnection" -> RuleAction.DropConnection
        else -> null
    }

    private fun JsonObject.str(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    private fun JsonObject.long(name: String): Long? = (this[name] as? JsonPrimitive)?.longOrNull

    private fun condition(t: RuleTarget): String {
        val url = when (t.kind) {
            TargetKind.EXACT_URL -> "req.url === ${js(t.value)}"
            TargetKind.PATH_ANY_QUERY -> "req.url.split(\"?\")[0] === ${js(t.value.substringBefore('?'))}"
            TargetKind.HOST -> "req.url.split(\"/\")[2] === ${js(hostOf(t.value))}"
        }
        return if (t.method != null) "$url && req.method === ${js(t.method)}" else url
    }

    /** A JavaScript string literal. */
    private fun js(s: String): String = buildString {
        append('"')
        for (c in s) when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            ' ' -> append("\\u2028")
            ' ' -> append("\\u2029")
            else -> append(c)
        }
        append('"')
    }

    private fun body(rule: Rule): List<String> {
        val once = rule.duration == RuleDuration.NEXT_REQUEST
        val text = actionText(rule.action)
        val describe = "description(${js("$text (rule)")});"
        /** `if (done) return; set done;` after the target check: the rule acts on the first match only. */
        val gate = if (once) " if (state.get(\"done\")) return; state.set(\"done\", true);" else ""
        return when (val a = rule.action) {
            is RuleAction.Delay -> listOf("function onRequest(req){ if(!match(req)) return;$gate sleep(${a.ms}); $describe }")
            is RuleAction.Slow -> listOf("function onResponse(res, req){ if(!match(req)) return;$gate throttle(${a.bytesPerSecond}); $describe }")
            is RuleAction.Error -> listOf(
                "function onRequest(req){ if(!match(req)) return;$gate $describe return respond({status:${a.status}, headers:{\"content-type\":${js(a.contentType)}}, body:${js(a.body)}}); }",
            )
            is RuleAction.Fail ->
                if (a.mode == FailMode.TIMEOUT) listOf("function onRequest(req){ if(!match(req)) return;$gate sleep(${maxOf(a.ms, HOLD_MS)}); $describe return drop(); }")
                else listOf("function onRequest(req){ if(!match(req)) return;$gate $describe return drop(); }")
            RuleAction.Offline -> {
                val g = if (once) " if (state.get(\"done\")) return; state.set(\"done\", true);" else ""
                listOf(
                    "function onRequest(req){$g $describe return drop(); }",
                    "function onWsReceive(msg, conn){$g $describe conn.close(); return drop(); }",
                    "function onWsSend(msg, conn){$g $describe conn.close(); return drop(); }",
                )
            }
            is RuleAction.DelayMessages -> listOf("function onWsReceive(msg, conn){ if(!match(conn)) return;$gate hold(${a.ms}); $describe }")
            is RuleAction.PauseStream -> {
                // The window is per connection; "next request" ends the rule once the first window has passed.
                val done = if (once) " else { state.set(\"done\", true); }" else ""
                val skip = if (once) " if (state.get(\"done\")) return;" else ""
                listOf(
                    "function onWsReceive(msg, conn){ if(!match(conn)) return;$skip var k = \"until:\" + conn.id; var until = state.get(k) || (Date.now() + ${a.ms}); state.set(k, until); " +
                        "if (Date.now() < until) { $describe return drop(); }$done }",
                )
            }
            RuleAction.DropConnection -> listOf("function onWsReceive(msg, conn){ if(!match(conn)) return;$gate $describe conn.close(); return drop(); }")
        }
    }
}
