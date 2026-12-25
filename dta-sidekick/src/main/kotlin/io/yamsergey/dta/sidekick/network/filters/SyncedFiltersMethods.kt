package io.yamsergey.dta.sidekick.network.filters

import io.yamsergey.dta.protocol.network.FilterEvents
import io.yamsergey.dta.protocol.network.SyncedFilters
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.protocol.rpc.InvalidParamsException
import io.yamsergey.dta.protocol.rpc.MethodRegistry
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * `network_filters_set` and `network_filters_get` (feature 081 FR-014): the computer's saved filters for this
 * app, copied one way onto the device. A set replaces the whole file and is announced as `network.filters.changed`
 * to every session. The device does not judge the words; whoever applies them does and states what it cannot parse.
 */
class SyncedFiltersMethods(
    private val store: SyncedFiltersStore,
    private val clock: () -> Long = System::currentTimeMillis,
    private val publish: (String, JsonElement?) -> Unit = { _, _ -> },
) {
    fun install(registry: MethodRegistry) {
        registry.register("network_filters_set") { ctx -> DtaJson.encodeToJsonElement(SyncedFilters.serializer(), set(ctx.params)) }
        registry.register("network_filters_get") { DtaJson.encodeToJsonElement(SyncedFilters.serializer(), get()) }
    }

    fun get(): SyncedFilters = store.read()

    fun set(params: JsonObject?): SyncedFilters {
        val array = params?.get("words") as? JsonArray ?: throw InvalidParamsException("network_filters_set requires 'words', an array of filter words")
        if (array.size > SyncedFilters.MAX_WORDS) throw InvalidParamsException("words: ${array.size} given; the limit is ${SyncedFilters.MAX_WORDS}")
        val words = array.map { e ->
            val w = (e as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw InvalidParamsException("words: every word is a string")
            if (w.length > SyncedFilters.MAX_WORD_CHARS) throw InvalidParamsException("words: a word is ${w.length} characters; the limit is ${SyncedFilters.MAX_WORD_CHARS}")
            w
        }
        val at = (params["syncedAtMs"] as? JsonPrimitive)?.longOrNull ?: clock()
        val stored = SyncedFilters(words, at)
        store.write(stored)
        publish(FilterEvents.CHANGED, DtaJson.encodeToJsonElement(SyncedFilters.serializer(), stored))
        return stored
    }
}
