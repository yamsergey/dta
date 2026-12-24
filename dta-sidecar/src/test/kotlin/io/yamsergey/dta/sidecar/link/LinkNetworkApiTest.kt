package io.yamsergey.dta.sidecar.link

import io.yamsergey.dta.protocol.network.BodyInfo
import io.yamsergey.dta.protocol.network.BodyPart
import io.yamsergey.dta.protocol.network.Completeness
import io.yamsergey.dta.protocol.network.Coverage
import io.yamsergey.dta.protocol.network.FeedBatch
import io.yamsergey.dta.protocol.network.FeedEnded
import io.yamsergey.dta.protocol.network.FeedOpenResult
import io.yamsergey.dta.protocol.network.HistoryContext
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import io.yamsergey.dta.protocol.network.JournalIdentityResult
import io.yamsergey.dta.protocol.network.NetworkEntry
import io.yamsergey.dta.protocol.rpc.CapabilityStatus
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.protocol.rpc.Event
import io.yamsergey.dta.protocol.rpc.RpcReply
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Following the app's feed over the link (feature 081): from now on, without reading its whole history first. */
class LinkNetworkApiTest {
    private val events = EventHub()
    private val calls = CopyOnWriteArrayList<Pair<String, JsonObject?>>()
    private var identity = JournalIdentityResult("j1", null, 10, true, HistoryContext("r1", Coverage(searched = 10, stored = 10, persisted = true), CapabilityStatus("network", CapabilityStatus.Status.AVAILABLE)))
    private var opened = FeedOpenResult(subscription = "f1")
    private var duringOpen: () -> Unit = {}

    private fun reply(element: JsonElement) = RpcReply(element)

    private val api = LinkNetworkApi({ method, params, _ ->
        calls += method to params
        when (method) {
            "network_identity" -> reply(DtaJson.encodeToJsonElement(JournalIdentityResult.serializer(), identity))
            "network_feed_open" -> { duringOpen(); reply(DtaJson.encodeToJsonElement(FeedOpenResult.serializer(), opened)) }
            else -> reply(JsonObject(emptyMap()))
        }
    }, events)

    private val batches = CopyOnWriteArrayList<FeedBatch>()
    private val ended = CopyOnWriteArrayList<FeedEnded>()
    private val listener = object : FeedListener {
        override fun onBatch(batch: FeedBatch) { batches += batch }
        override fun onEnded(ended: FeedEnded) { this@LinkNetworkApiTest.ended += ended }
    }

    private fun entry(n: Int): NetworkEntry = HttpEntry("r1:$n", "r1", 1_700_000_000_000L + n, "okhttp3", method = "GET", url = "http://h/$n", state = HttpState.COMPLETE, status = 200)

    private fun batch(subscription: String, vararg n: Int) = Event(FeedBatch.EVENT, 1, DtaJson.encodeToJsonElement(FeedBatch.serializer(), FeedBatch(subscription, "j1", "a", "b", n.map(::entry))))

    @Test
    fun `the feed opens from now and no history is read first`() {
        val feed = api.openFeed(listener)
        assertNotNull(feed)
        assertEquals(listOf("network_identity", "network_feed_open"), calls.map { it.first }, "no network_journal page is asked for")
        val params = calls.last().second!!
        assertEquals("j1", params["journalId"]!!.jsonPrimitive.content)
        assertEquals("${Int.MAX_VALUE}:0", params["after"]!!.jsonPrimitive.content, "a position past the end of the journal")
    }

    @Test
    fun `batches of the opened subscription reach the listener and others do not`() {
        api.openFeed(listener)
        events.dispatch(batch("f1", 1, 2))
        events.dispatch(batch("other", 3))
        assertEquals(listOf("r1:1", "r1:2"), batches.single().records.map { it.id })
    }

    @Test
    fun `a batch that arrives while the feed is being opened is not lost`() {
        duringOpen = { events.dispatch(batch("f1", 7)) }
        api.openFeed(listener)
        assertEquals(listOf("r1:7"), batches.single().records.map { it.id })
        events.dispatch(batch("f1", 8))
        assertEquals(2, batches.size)
    }

    @Test
    fun `the end of a feed reaches the listener, and closing it tells the app`() {
        val feed = api.openFeed(listener)!!
        events.dispatch(Event(FeedEnded.EVENT, 2, DtaJson.encodeToJsonElement(FeedEnded.serializer(), FeedEnded("f1", FeedEnded.REPLACED, "x"))))
        assertEquals(FeedEnded.REPLACED, ended.single().reason)
        feed.close()
        assertEquals("network_feed_close", calls.last().first)
        assertEquals("f1", calls.last().second!!["subscription"]!!.jsonPrimitive.content)
        events.dispatch(batch("f1", 9))
        assertTrue(batches.isEmpty(), "nothing after close")
    }

    @Test
    fun `an app that keeps no journal or is still reading it gives no feed`() {
        identity = identity.copy(persisted = false)
        assertNull(api.openFeed(listener))
        identity = identity.copy(persisted = true)
        opened = FeedOpenResult(refused = FeedOpenResult.READING)
        assertNull(api.openFeed(listener))
    }
}
