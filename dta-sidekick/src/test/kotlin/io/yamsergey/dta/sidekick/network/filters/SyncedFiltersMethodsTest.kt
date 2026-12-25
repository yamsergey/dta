package io.yamsergey.dta.sidekick.network.filters

import io.yamsergey.dta.protocol.network.FilterEvents
import io.yamsergey.dta.protocol.network.SyncedFilters
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.protocol.rpc.InvalidParamsException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Feature 081 FR-014: the computer's saved filters, copied one way onto the device (`network_filters_set` / `_get`). */
class SyncedFiltersMethodsTest {
    @TempDir
    lateinit var dir: File

    private var now = 5_000L
    private val events = mutableListOf<Pair<String, JsonElement?>>()
    private val methods by lazy { SyncedFiltersMethods(SyncedFiltersStore(dir), clock = { now }, publish = { n, d -> events += n to d }) }

    private fun params(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject

    @Test
    fun `never synced reads as no words and no time`() {
        val got = methods.get()
        assertEquals(emptyList(), got.words)
        assertNull(got.syncedAtMs)
    }

    @Test
    fun `set stores the words with the given time, answers them and announces the change`() {
        val stored = methods.set(params("""{"words":["-host:telemetry.example.test","-path:/health"],"syncedAtMs":1234}"""))
        assertEquals(listOf("-host:telemetry.example.test", "-path:/health"), stored.words)
        assertEquals(1234L, stored.syncedAtMs)
        assertEquals(stored, SyncedFiltersStore(dir).read())
        assertEquals(FilterEvents.CHANGED, events.single().first)
        assertEquals(stored, DtaJson.decodeFromJsonElement(SyncedFilters.serializer(), events.single().second!!))
    }

    @Test
    fun `without a time the device clock is used`() {
        assertEquals(5_000L, methods.set(params("""{"words":["a:b"]}""")).syncedAtMs)
    }

    @Test
    fun `a set replaces the whole set, so a filter removed on the computer is gone`() {
        methods.set(params("""{"words":["-host:a.example.test","-path:/health"]}"""))
        now = 9_000
        methods.set(params("""{"words":["-path:/health"]}"""))
        assertEquals(listOf("-path:/health"), methods.get().words)
        assertEquals(9_000L, methods.get().syncedAtMs)
    }

    @Test
    fun `an empty set is a sync too`() {
        methods.set(params("""{"words":["-path:/health"]}"""))
        val cleared = methods.set(params("""{"words":[]}"""))
        assertEquals(emptyList(), cleared.words)
        assertEquals(5_000L, methods.get().syncedAtMs, "the time stays: the computer did sync")
    }

    @Test
    fun `a word the device cannot parse is kept as sent`() {
        methods.set(params("""{"words":["nosuchkey:1"]}"""))
        assertEquals(listOf("nosuchkey:1"), methods.get().words)
    }

    @Test
    fun `bad params are refused with their reason and nothing changes`() {
        methods.set(params("""{"words":["a:b"]}"""))
        events.clear()
        assertTrue("words" in assertFailsWith<InvalidParamsException> { methods.set(params("""{}""")) }.message!!)
        assertTrue("200" in assertFailsWith<InvalidParamsException> {
            methods.set(params("""{"words":[${(1..201).joinToString(",") { "\"a:$it\"" }}]}"""))
        }.message!!)
        assertTrue("500" in assertFailsWith<InvalidParamsException> {
            methods.set(params("""{"words":["a:${"x".repeat(501)}"]}"""))
        }.message!!)
        assertEquals(listOf("a:b"), methods.get().words)
        assertEquals(emptyList(), events)
    }

    @Test
    fun `an unreadable file reads as never synced`() {
        File(dir, "saved-filters.json").writeText("{not json")
        assertEquals(SyncedFilters(), SyncedFiltersStore(dir).read())
    }

    @Test
    fun `the store writes through a temp file and leaves none behind`() {
        SyncedFiltersStore(dir).write(SyncedFilters(listOf("a:b"), 1))
        assertEquals(listOf("saved-filters.json"), dir.list()!!.toList())
    }

    @Test
    fun `a folder that cannot be written fails the call, stated`() {
        val blocked = File(dir, "f").apply { writeText("x") }
        val m = SyncedFiltersMethods(SyncedFiltersStore(File(blocked, "sub")), clock = { 1 }, publish = { _, _ -> })
        val e = assertFailsWith<IllegalStateException> { m.set(params("""{"words":["a:b"]}""")) }
        assertTrue("saved filters" in e.message!!, e.message)
    }
}
