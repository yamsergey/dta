package io.yamsergey.dta.protocol.data

import io.yamsergey.dta.protocol.network.MaskedLocation
import io.yamsergey.dta.protocol.network.RedactionInfo
import io.yamsergey.dta.protocol.network.Redactor
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Feature 077 (R10, FR-027), generalising 074's heap masking: for agents every scalar value of the app is masked by value,
 * as `[redacted len=N #fp12]` with the keyed fingerprint (072; names do not decide, so `MODE_PRIVATE` is as masked as
 * `password`). Names, keys, types, ids, counts, nulls and the shape of nested values stay readable, so an agent can still
 * walk the data. One pass per answer counts what it masked and lists the places (up to [MAX_LISTED]).
 *
 * The plugin (the `ide` connection) never goes through here; the daemon decides by the connection's kind.
 */
object ValueRedaction {
    /** Masked places listed in a heap answer (074); the rest are counted in the notes. */
    const val MAX_LISTED = 200

    /** Masked places listed in the answers that can hold hundreds (ViewModels, rows, a page of elements): the count says the rest. */
    const val MAX_LISTED_ANSWER = 20

    /** One masking pass over an answer. */
    class Pass(private val listed: Int = MAX_LISTED_ANSWER) {
        private val masked = ArrayList<MaskedLocation>()
        var total = 0
            private set

        fun text(place: String, value: String): String {
            total++
            val shown = ArrayList<MaskedLocation>(1)
            val mask = Redactor.hide(value, place, shown)
            if (masked.size < listed) masked += shown
            return mask
        }

        /** Every primitive of [v] masked; object keys, nulls and the nesting stay, and what is at a place of [keep] (no value of the app). */
        fun json(place: String, v: JsonElement, keep: List<List<String>>? = null): JsonElement {
            val kept = keep?.toHashSet().orEmpty()
            fun mask(place: String, v: JsonElement, at: List<String>): JsonElement = when (v) {
                is JsonNull -> v
                is JsonObject -> JsonObject(v.mapValues { (k, x) -> mask("$place.$k", x, if (kept.isEmpty()) at else at + k) })
                is JsonArray -> JsonArray(v.mapIndexed { i, x -> mask("$place[$i]", x, if (kept.isEmpty()) at else at + "$i") })
                is JsonPrimitive -> if (at in kept) v else JsonPrimitive(text(place, v.content))
            }
            return mask(place, v, emptyList())
        }

        val unlisted: Int get() = total - masked.size

        fun info(withheld: List<String> = emptyList()): RedactionInfo =
            RedactionInfo(masked = masked, withheld = withheld + listOfNotNull("${unlisted} more masked values are not listed individually".takeIf { unlisted > 0 }))
    }

    /** Heap fields (074 B3): a reference field has no value to mask; its id and class stay. */
    fun heapFields(f: HeapFields): Pair<HeapFields, RedactionInfo> {
        // 078: an array's or a collection's page can hold a thousand values, and each mask shows its own length and fingerprint.
        val pass = Pass(if (f.elements != null) MAX_LISTED_ANSWER else MAX_LISTED)
        val fields = f.fields.map { fld ->
            val here = "instance ${f.instance} field ${fld.name}"
            val value = fld.value?.let { pass.json(here, it, fld.nonValues) }
            fld.copy(value = value, nonValues = null, key = fld.key?.let { k -> k.copy(value = k.value?.let { pass.json("$here key", it, k.nonValues) }, nonValues = null) })
        }
        val notes = if (pass.unlisted > 0) f.notes + "${pass.unlisted} more masked values are not listed individually" else f.notes
        return f.copy(fields = fields, notes = notes) to pass.info()
    }

    private fun property(pass: Pass, place: String, p: PropertyInfo): PropertyInfo {
        val here = "$place ${p.path}"
        return p.copy(
            // A reference's value is its class (or "→ function"), by its kind: nothing of the app to hide.
            value = if (p.kind == "reference") p.value else p.value?.let { pass.json("$here value", it, p.nonValues) },
            short = p.short?.let { if (p.hasValues) pass.text("$here short", it) else it },
        )
    }

    /**
     * An answer without [PropertyInfo.nonValues], for who reads it as JSON only. The mask keeps them: who draws a value
     * (the plugin, the CLI) needs to know which places hold a function and no string of the app.
     */
    fun unmarked(l: ViewModelList): ViewModelList {
        fun bare(p: PropertyInfo) = p.copy(nonValues = null)
        return l.copy(viewModels = l.viewModels.map { vm -> vm.copy(properties = vm.properties.map(::bare), savedState = vm.savedState?.map(::bare)) })
    }

    fun unmarked(p: ViewModelPart): ViewModelPart = p.copy(nonValues = null, children = p.children.map { it.copy(nonValues = null) })

    fun unmarked(f: HeapFields): HeapFields = f.copy(fields = f.fields.map { it.copy(nonValues = null, key = it.key?.copy(nonValues = null)) })

    fun viewModels(l: ViewModelList): Pair<ViewModelList, RedactionInfo> {
        val pass = Pass()
        val vms = l.viewModels.map { vm ->
            val place = "viewmodel ${vm.id}"
            vm.copy(properties = vm.properties.map { property(pass, place, it) }, savedState = vm.savedState?.map { property(pass, "$place saved", it) })
        }
        return l.copy(viewModels = vms) to pass.info()
    }

    fun viewModelPart(p: ViewModelPart): Pair<ViewModelPart, RedactionInfo> {
        val pass = Pass()
        val place = "part ${p.part}"
        val masked = p.copy(
            short = if (p.hasValues) pass.text("$place short", p.short) else p.short,
            value = p.value?.let { pass.json("$place value", it, p.nonValues) },
            children = p.children.map { property(pass, place, it) },
        )
        return masked to pass.info()
    }

    /** Route arguments, and a Navigation 3 key (its rendering and the route made from it). */
    fun navigation(n: NavigationState): Pair<NavigationState, RedactionInfo> {
        val pass = Pass()
        val hosts = n.hosts.map { h ->
            h.copy(backStack = h.backStack.mapIndexed { i, e ->
                val place = "navigation ${h.id} entry $i"
                e.copy(
                    arguments = e.arguments.mapValues { (k, v) -> pass.text("$place argument $k", v) },
                    key = e.key?.let { pass.json("$place key", it) },
                    // A Navigation 3 route is made from the key's own text.
                    route = if (e.key != null) e.route?.let { pass.text("$place route", it) } else e.route,
                )
            })
        }
        return n.copy(hosts = hosts) to pass.info()
    }

    private fun fragment(pass: Pass, place: String, f: FragmentInfo): FragmentInfo =
        f.copy(
            arguments = f.arguments.mapValues { (k, v) -> pass.text("$place fragment ${f.className} argument $k", v) },
            children = f.children.map { fragment(pass, place, it) },
        )

    /** Intent extras, fragment arguments, and the data of the intent (a URI may carry a value). */
    fun activities(a: RuntimeActivities): Pair<RuntimeActivities, RedactionInfo> {
        val pass = Pass()
        val acts = a.activities.map { act ->
            val place = "activity ${act.id}"
            act.copy(
                intent = act.intent?.split(' ')?.joinToString(" ") { if ("://" in it || it.contains(':') && it.contains('?')) pass.text("$place intent data", it) else it },
                intentExtras = act.intentExtras.mapValues { (k, v) -> pass.text("$place extra $k", v) },
                fragments = act.fragments.map { fragment(pass, place, it) },
            )
        }
        return a.copy(activities = acts) to pass.info()
    }

    fun prefs(c: PrefsContent): Pair<PrefsContent, RedactionInfo> {
        val pass = Pass()
        return c.copy(entries = c.entries.map { it.copy(value = pass.json("${c.store} ${it.key}", it.value)) }) to pass.info()
    }

    fun query(q: QueryPage): Pair<QueryPage, RedactionInfo> {
        val pass = Pass()
        val rows = q.rows.mapIndexed { r, row ->
            row.mapIndexed { i, cell ->
                if (cell.type == CellType.NULL || cell.value == null) cell
                else cell.copy(value = pass.text("${q.store} row ${q.offset + r} ${q.columns.getOrNull(i) ?: i}", cell.value))
            }
        }
        return q.copy(rows = rows) to pass.info()
    }

    /** A Proto DataStore's decoded fields; its raw bytes are not given at all. */
    fun proto(c: ProtoContent): Pair<ProtoContent, RedactionInfo> {
        val pass = Pass()
        val masked = c.copy(base64 = "", decoded = c.decoded?.let { pass.json("${c.store} field", it) })
        return masked to pass.info(listOf("the raw bytes (base64) of ${c.store} are not given: they hold the values"))
    }

    /** A text file is one value: masked whole. */
    fun fileText(c: FileContent): Pair<FileContent, RedactionInfo> {
        val pass = Pass()
        return c.copy(text = c.text?.let { pass.text("file ${c.path}", it) }) to pass.info()
    }
}
