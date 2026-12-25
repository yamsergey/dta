package io.yamsergey.dta.sidekick.network.store

import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import io.yamsergey.dta.protocol.rpc.CapabilityStatus
import io.yamsergey.dta.sidekick.network.NetworkMethods
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Feature 081 smoke finding: after an app start over a big history the first list took minutes (the earlier runs were read, twice).
 * A list of the app's current run does not need the earlier runs: it answers from this run's own entries, before and after the
 * earlier runs are read, and the earlier runs' lines are not read for it.
 */
class CurrentRunListTest {
    @TempDir
    lateinit var dir: File

    private var now = 1_000L
    private val opened = mutableListOf<NetworkStore>()

    @AfterEach
    fun close() = opened.forEach { it.close() }

    private fun store(pid: Int, beforeLoad: () -> Unit = {}) = NetworkStore(
        storage = StorageDir(dir), pid = pid, clock = { now++ }, bounds = StoreBounds(segmentBytes = 4_000), recentWindow = 10, beforeLoad = beforeLoad,
    ).also { opened += it }

    private fun call(s: NetworkStore, run: Boolean = true): NetworkMethods = NetworkMethods(s) { CapabilityStatus("network", CapabilityStatus.Status.AVAILABLE) }

    private fun entry(s: NetworkStore, i: Int) = HttpEntry(s.nextId(), s.runId, now++, "okhttp3", method = "GET", url = "http://h/$i", state = HttpState.COMPLETE, status = 200)

    private val current = JsonObject(mapOf("filter" to JsonObject(mapOf("runs" to JsonPrimitive("current"))), "limit" to JsonPrimitive(100)))

    private fun earlierRun(count: Int) {
        val first = store(1)
        assertTrue(first.awaitLoaded())
        repeat(count) { first.upsert(entry(first, it)) }
        first.flush()
        first.close()
        opened.remove(first)
    }

    @Test
    fun `the first list of the current run does not read the earlier runs`() {
        earlierRun(600)
        val s = store(2)
        assertTrue(s.awaitLoaded())
        repeat(5) { s.upsert(entry(s, 1000 + it)) }
        s.flush()
        val before = s.linesReadForTest
        val page = call(s).list(current)
        assertEquals(5, page.entries.size)
        assertTrue(s.linesReadForTest - before <= 20, "read ${s.linesReadForTest - before} lines for a run of 5 entries")
    }

    @Test
    fun `while the earlier runs are still read the current run is listed at once`() {
        earlierRun(300)
        val release = CountDownLatch(1)
        val s = store(3, beforeLoad = { release.await(30, TimeUnit.SECONDS) })
        repeat(4) { s.upsert(entry(s, it)) }
        assertTrue(s.isReading)
        val page = call(s).list(current)
        assertEquals(4, page.entries.size)
        assertTrue(s.isReading, "the answer did not wait for the load")
        release.countDown()
    }

    @Test
    fun `newest first and the entries updated after the first list are seen`() {
        earlierRun(50)
        val s = store(4)
        assertTrue(s.awaitLoaded())
        val first = entry(s, 1).also { s.upsert(it) }
        s.flush()
        val m = call(s)
        assertEquals(listOf(first.id), m.list(current).entries.map { it.id })
        val second = entry(s, 2).also { s.upsert(it) }
        s.flush()
        assertEquals(listOf(second.id, first.id), m.list(current).entries.map { it.id })
    }

    @Test
    fun `a list of every run waits for the load and says when it is partial`() {
        earlierRun(100)
        val release = CountDownLatch(1)
        val s = store(5, beforeLoad = { release.await(30, TimeUnit.SECONDS) })
        repeat(2) { s.upsert(entry(s, it)) }
        val all = JsonObject(mapOf("filter" to JsonObject(mapOf("runs" to JsonPrimitive("all")))))
        val page = call(s).list(all)
        assertEquals(2, page.entries.size, "what is ready: this run's entries")
        assertTrue(page.degraded.orEmpty().any { it.reason == "network-history-loading" }, "the rest is stated as still loading: ${page.degraded}")
        release.countDown()
    }

    @Test
    fun `an entry of the current run, a socket with its messages included, is read without the earlier runs`() {
        earlierRun(600)
        val s = store(6)
        assertTrue(s.awaitLoaded())
        val ws = io.yamsergey.dta.protocol.network.WsConnectionEntry(s.nextId(), s.runId, now++, "okhttp3-ws", url = "wss://h/live", state = io.yamsergey.dta.protocol.network.WsState.OPEN, messageCount = 3)
        s.upsert(ws)
        repeat(3) { i ->
            s.upsert(io.yamsergey.dta.protocol.network.WsMessageEntry(s.nextId(), s.runId, now++, "okhttp3-ws", connectionId = ws.id, direction = io.yamsergey.dta.protocol.network.Direction.IN,
                opcode = io.yamsergey.dta.protocol.network.MessageOpcode.TEXT, payload = io.yamsergey.dta.protocol.network.BodyInfo(io.yamsergey.dta.protocol.network.BodyPart.MESSAGE, 2, completeness = io.yamsergey.dta.protocol.network.Completeness.COMPLETE, preview = "m$i")))
        }
        s.flush()
        val before = s.linesReadForTest
        val detail = call(s).entry(JsonObject(mapOf("id" to JsonPrimitive(ws.id))))
        assertEquals(3, detail.messages?.size)
        assertTrue(s.linesReadForTest - before <= 20, "read ${s.linesReadForTest - before} lines")
    }
}
