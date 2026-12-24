package io.yamsergey.dta.sidekick.network

import io.yamsergey.dta.protocol.network.FeedBatch
import io.yamsergey.dta.protocol.network.FeedEnded
import io.yamsergey.dta.protocol.network.FeedOpenParams
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.sidekick.network.store.NetworkStore
import io.yamsergey.dta.sidekick.network.store.StorageDir
import io.yamsergey.dta.sidekick.network.store.StoreBounds
import kotlinx.serialization.json.JsonElement
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Feature 081 (A3): the feed is per session; two sessions hold one subscription each. */
class NetworkFeedSessionsTest {
    @TempDir
    lateinit var dir: File

    private lateinit var store: NetworkStore
    private lateinit var feed: NetworkFeed

    private class Sink {
        val batches = CopyOnWriteArrayList<Pair<Long, FeedBatch>>()
        val ended = CopyOnWriteArrayList<Pair<Long, FeedEnded>>()
        fun send(session: Long, name: String, data: JsonElement?) {
            when (name) {
                FeedBatch.EVENT -> batches += session to DtaJson.decodeFromJsonElement(FeedBatch.serializer(), data!!)
                FeedEnded.EVENT -> ended += session to DtaJson.decodeFromJsonElement(FeedEnded.serializer(), data!!)
            }
        }
        fun records(session: Long) = batches.filter { it.first == session }.flatMap { it.second.records }.map { it.id }
    }

    private val sink = Sink()

    private fun setUp() {
        store = NetworkStore(StorageDir(dir), pid = 42, bounds = StoreBounds())
        assertTrue(store.awaitLoaded())
        feed = NetworkFeed(store, sink::send)
    }

    @AfterEach
    fun close() {
        if (::feed.isInitialized) feed.close()
        if (::store.isInitialized) store.close()
    }

    private fun http() = HttpEntry(store.nextId(), store.runId, System.currentTimeMillis(), "okhttp3", method = "GET", url = "http://h/x", state = HttpState.COMPLETE)

    private fun waitFor(what: String, check: () -> Boolean) {
        val until = System.currentTimeMillis() + 10_000
        while (!check()) { assertTrue(System.currentTimeMillis() < until, "timed out: $what"); Thread.sleep(5) }
    }

    private fun open(session: Long): String {
        val id = store.identity()
        return assertNotNull(feed.open(session, FeedOpenParams(id.journalId, store.journal(null, 1).next)).subscription)
    }

    @Test
    fun `two sessions open feeds and neither ends the other`() {
        setUp()
        store.upsert(http()); store.flush()
        val a = open(1)
        val b = open(2)
        assertNotEquals(a, b)
        repeat(3) { store.upsert(http()) }
        store.flush()
        waitFor("both get the records") { sink.records(1).size >= 3 && sink.records(2).size >= 3 }
        assertTrue(sink.ended.isEmpty(), "nobody was ended: ${sink.ended}")
        assertEquals(2, feed.count())
    }

    @Test
    fun `the same session opening again ends its own with REPLACED only`() {
        setUp()
        store.upsert(http()); store.flush()
        val first = open(1)
        open(2)
        val again = open(1)
        assertNotEquals(first, again)
        waitFor("the replaced one is told") { sink.ended.any { it.second.subscription == first } }
        assertEquals(listOf(1L to FeedEnded.REPLACED), sink.ended.map { it.first to it.second.reason })
        assertEquals(again, feed.current(1))
        assertNotNull(feed.current(2))
    }

    @Test
    fun `batches reach only the session of their subscription`() {
        setUp()
        store.upsert(http()); store.flush()
        val a = open(1)
        store.upsert(http()); store.flush()
        waitFor("a gets it") { sink.records(1).isNotEmpty() }
        assertTrue(sink.records(2).isEmpty())
        assertTrue(sink.batches.all { it.second.subscription == a })
    }

    @Test
    fun `a session closing ends its subscription only`() {
        setUp()
        store.upsert(http()); store.flush()
        open(1)
        open(2)
        feed.sessionClosed(1)
        assertNull(feed.current(1))
        assertNotNull(feed.current(2))
        val before = sink.records(2).size
        store.upsert(http()); store.flush()
        waitFor("the other goes on") { sink.records(2).size > before }
        assertTrue(sink.records(1).isEmpty())
    }

    @Test
    fun `closing by id is for the owner session only`() {
        setUp()
        store.upsert(http()); store.flush()
        val a = open(1)
        feed.close(2, a)
        assertEquals(a, feed.current(1))
        feed.close(1, a)
        assertNull(feed.current(1))
    }
}
