package io.yamsergey.dta.daemon.answers

import io.yamsergey.dta.daemon.files.AnswerFile
import io.yamsergey.dta.protocol.answers.FileTarget
import io.yamsergey.dta.protocol.answers.OmittedItem
import io.yamsergey.dta.protocol.rpc.DtaJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 077 G1 (FR-001, FR-002, FR-011): an operation whose answer can hold a long list gives an agent (concise form) the leading
 * items that fit the overview's budget and says what it left out and how to read it: the cursor to go on at (when the
 * operation has one), a narrower request, and always `output` for the whole answer. Nothing is cut silently, and the agent
 * server's bound stays a net that nothing falls into.
 *
 * A [Spec] names the answer's lists (top-level keys holding an array, or an object read as a map of entries).
 */
object AnswerFit {
    /** Half of the agent server's default bound, as the layout overview (R4). */
    const val BUDGET = io.yamsergey.dta.daemon.layout.LayoutOverview.BUDGET

    /** A detailed answer to an agent is held to the bound's room (the layout's opening budget), not to half of it. */
    const val BOUND_BUDGET = io.yamsergey.dta.daemon.layout.LayoutOverview.OPEN_BUDGET

    /** What the call adds around the handler's answer (the selection, the masking statement): kept free in every budget (D-244). */
    const val ENVELOPE = 1024

    class Spec(
        /** Top-level keys of the lists, each an array or (a map) an object. */
        val keys: List<String>,
        /** What narrows the answer besides the file, in the words of the `how`. */
        val narrowing: String? = null,
        /** The newest items are the last: keep the tail, say how many older ones were left out. */
        val keepTail: Boolean = false,
        /** The cursor after [kept] items of the list [key] (null: this list has none), and the parameter that takes it. */
        val cursorParam: String? = null,
        val cursor: ((answer: JsonObject, key: String, kept: List<JsonElement>) -> String?)? = null,
        /** The answer's own field holding that cursor, set to it. */
        val cursorField: String? = null,
        /** Top-level objects keyed by an item's `id`, cut with the items (a network page's `hits`). */
        val byRow: List<String> = emptyList(),
        /** Items of a list the handler never put in the answer (a page's limit, an array's cap), per list key: stated with the ones cut here (X: no silent cut). */
        val beyond: ((JsonObject) -> Map<String, Int>)? = null,
        /** With [beyond]: the kind its entry has in `omitted` (null: it joins the items cut for the budget). A page's rest is its own reason: `more`. */
        val beyondKind: String? = null,
        /** The handler writes the file itself (`output` pages through the operation); only the cut is done here. */
        val ownFile: Boolean = false,
    )

    private fun size(answer: JsonObject) = DtaJson.encodeToString(JsonObject.serializer(), answer).toByteArray(Charsets.UTF_8).size

    private fun itemsOf(e: JsonElement?): List<JsonElement> = when (e) {
        is JsonArray -> e.toList()
        is JsonObject -> e.entries.map { (k, v) -> JsonObject(mapOf("key" to JsonPrimitive(k), "value" to v)) }
        else -> emptyList()
    }

    private fun rebuild(original: JsonElement?, kept: List<JsonElement>): JsonElement = when (original) {
        is JsonObject -> JsonObject(kept.associate { (it as JsonObject)["key"]!!.let { k -> (k as JsonPrimitive).content } to it["value"]!! })
        else -> JsonArray(kept)
    }

    /** [answer] within [budget] bytes: the longest lists cut until it fits, with `omitted` and `how` saying what is left out. */
    fun fit(op: String, answer: JsonObject, spec: Spec, whole: Int = BUDGET): JsonObject {
        val budget = whole - ENVELOPE
        val extra = spec.beyond?.invoke(answer).orEmpty().filterValues { it > 0 }
        if (extra.isEmpty() && size(answer) <= budget) return answer
        var cur = answer
        val separate = spec.beyondKind != null
        val removed = linkedMapOf<String, Int>().also { if (!separate) it.putAll(extra) }
        val totals = spec.keys.associateWith { itemsOf(answer[it]).size + (if (separate) 0 else extra[it] ?: 0) }
        val cursors = linkedMapOf<String, String>()
        extra.keys.forEach { cursors.putAll(cursorFor(spec, answer, it, answer)) }

        fun candidate(base: JsonObject, key: String, keep: Int): JsonObject {
            val all = itemsOf(base[key])
            val kept = if (spec.keepTail) all.takeLast(keep) else all.take(keep)
            var next = JsonObject(base + (key to rebuild(base[key], kept)))
            val ids = if (spec.byRow.isEmpty()) emptySet() else kept.mapNotNull { ((it as? JsonObject)?.get("id") as? JsonPrimitive)?.content }.toSet()
            for (k in spec.byRow) (next[k] as? JsonObject)?.let { m -> next = JsonObject(next + (k to JsonObject(m.filterKeys { it in ids }))) }
            val cursorValue = spec.cursor?.invoke(answer, key, kept)
            if (cursorValue != null && spec.cursorField != null) next = JsonObject(next + (spec.cursorField to JsonPrimitive(cursorValue)))
            return next
        }

        fun withStatement(base: JsonObject, left: Map<String, Int>, cursorBy: Map<String, String>): JsonObject {
            val rest = if (separate) extra.map { (key, n) -> Left(key, n, itemsOf(answer[key]).size + n, cursorBy[key], spec.beyondKind!!) } else emptyList()
            if (left.isEmpty() && rest.isEmpty()) return base
            return statement(op, base, left.map { (key, n) -> Left(key, n, totals.getValue(key), cursorBy[key]) } + rest, spec)
        }

        while (size(withStatement(cur, removed, cursors)) > budget) {
            val key = spec.keys.filter { itemsOf(cur[it]).isNotEmpty() }.maxByOrNull { DtaJson.encodeToString(JsonElement.serializer(), cur[it]!!).length } ?: break
            val have = itemsOf(cur[key]).size
            // The most items of this list that keep the answer within the budget (none, when even one does not fit).
            var lo = 0
            var hi = have - 1
            while (lo < hi) {
                val mid = (lo + hi + 1) / 2
                val c = candidate(cur, key, mid)
                val step = removed + (key to (removed[key] ?: 0) + have - mid)
                if (size(withStatement(c, step, cursors + cursorFor(spec, answer, key, c))) <= budget) lo = mid else hi = mid - 1
            }
            cur = candidate(cur, key, lo)
            removed[key] = (removed[key] ?: 0) + have - lo
            cursorFor(spec, answer, key, cur).let { cursors.putAll(it) }
        }
        return withStatement(cur, removed, cursors)
    }

    /** [n] items of the list [key] (of [total]) left out; [cursor] is the value of the spec's cursor parameter that reads on. */
    class Left(val key: String, val n: Int, val total: Int, val cursor: String?, val kind: String = OmittedItem.ITEMS)

    /** [answer] with `omitted` and `how` for what [left] names (the one place the words are). */
    fun statement(op: String, answer: JsonObject, left: List<Left>, spec: Spec): JsonObject {
        val omitted = left.map { OmittedItem(it.kind, count = it.n, next = it.cursor, list = it.key) }
        val parts = left.map { if (it.kind == OmittedItem.MORE) "${it.n} more ${it.key} after this page" else "${it.n} of ${it.total} ${it.key}" + if (spec.keepTail) " (the oldest)" else " (the last ones)" }
        val cursor = left.firstNotNullOfOrNull { it.cursor }
        val cursorText = if (spec.cursorParam != null && cursor != null) "call again with ${spec.cursorParam}=$cursor to read on, " else ""
        val how = "$op left out ${parts.joinToString(", ")}: ${cursorText}${spec.narrowing?.let { "narrow it ($it), or " } ?: ""}give output=<file> to write the whole answer to a file"
        val said = (answer["how"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        return JsonObject(
            answer + ("omitted" to DtaJson.encodeToJsonElement(kotlinx.serialization.builtins.ListSerializer(OmittedItem.serializer()), omitted + existing(answer))) + ("how" to JsonPrimitive(if (said != null) "$said; $how" else how)),
        )
    }

    private fun existing(answer: JsonObject): List<OmittedItem> =
        (answer["omitted"] as? JsonArray)?.map { DtaJson.decodeFromJsonElement(OmittedItem.serializer(), it) }.orEmpty()

    private fun cursorFor(spec: Spec, base: JsonObject, key: String, answer: JsonObject): Map<String, String> {
        val kept = itemsOf(answer[key])
        val c = spec.cursor?.invoke(base, key, kept) ?: return emptyMap()
        return mapOf(key to c)
    }

    /** The whole answer as JSON Lines: a header line (everything but the lists), then one line per item (`{"<list>": item}` when there are several lists). */
    fun write(files: AnswerFile, path: String?, op: String, header: JsonObject, answer: JsonObject, spec: Spec): FileTarget {
        val lists = spec.keys.filter { answer[it] != null }
        val head = JsonObject(header + answer.filterKeys { it !in lists })
        val items = lists.asSequence().flatMap { key ->
            itemsOf(answer[key]).asSequence().map { item -> if (lists.size == 1) item else JsonObject(mapOf(key to item)) }
        }
        return files.writeLines(path, op, head, items)
    }

    /** What an operation with `output` answers: where the whole answer went, and what else the answer says besides its lists. */
    fun fileAnswer(target: FileTarget, answer: JsonObject, spec: Spec): JsonObject = buildJsonObject {
        put("file", DtaJson.encodeToJsonElement(FileTarget.serializer(), target))
        answer.filterKeys { it !in spec.keys }.forEach { (k, v) -> put(k, v) }
        spec.keys.forEach { k -> answer[k]?.let { put(k, itemsOf(it).size) } }
    }
}
