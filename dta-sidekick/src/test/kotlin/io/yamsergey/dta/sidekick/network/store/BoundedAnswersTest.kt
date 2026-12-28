package io.yamsergey.dta.sidekick.network.store

import io.yamsergey.dta.protocol.rpc.CapabilityStatus
import io.yamsergey.dta.protocol.network.BodyInfo
import io.yamsergey.dta.protocol.network.BodyPart
import io.yamsergey.dta.protocol.network.Completeness
import io.yamsergey.dta.protocol.network.Direction
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import io.yamsergey.dta.protocol.network.MessageOpcode
import io.yamsergey.dta.protocol.network.NetworkEntry
import io.yamsergey.dta.protocol.network.NetworkHistoryView
import io.yamsergey.dta.protocol.network.NetworkPage
import io.yamsergey.dta.protocol.network.NetworkQuery
import io.yamsergey.dta.protocol.network.WsConnectionEntry
import io.yamsergey.dta.protocol.network.WsMessageEntry
import io.yamsergey.dta.protocol.network.WsState
import io.yamsergey.dta.sidekick.network.NetworkMethods
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The store lives in the app's own heap: what it holds after an answer, and reads for a socket's page, does not grow with the
 * history (an app of a 192 MB heap ran out of memory with a connection screen open over 150,000 entries).
 */
class BoundedAnswersTest {
    @TempDir
    lateinit var dir: File

    private var now = 1_000L
    private val opened = mutableListOf<NetworkStore>()

    @AfterEach
    fun close() = opened.forEach { it.close() }

    private fun store(pid: Int = 7) = NetworkStore(
        storage = StorageDir(dir), pid = pid, clock = { now++ }, bounds = StoreBounds(segmentBytes = 8_000), recentWindow = 20,
    ).also { opened += it; assertTrue(it.awaitLoaded()) }

    private fun methods(s: NetworkStore) = NetworkMethods(s) { CapabilityStatus("network", CapabilityStatus.Status.AVAILABLE) }

    private fun socket(s: NetworkStore, state: WsState = WsState.OPEN) =
        WsConnectionEntry(s.nextId(), s.runId, now++, "okhttp3-ws", url = "wss://h/live", state = state)

    private fun message(s: NetworkStore, ws: WsConnectionEntry, i: Int) = WsMessageEntry(
        s.nextId(), s.runId, now++, "okhttp3-ws", connectionId = ws.id, direction = Direction.IN, opcode = MessageOpcode.TEXT,
        payload = BodyInfo(BodyPart.MESSAGE, 6, completeness = Completeness.COMPLETE, preview = "m$i"),
    )

    private fun http(s: NetworkStore, i: Int) =
        HttpEntry(s.nextId(), s.runId, now++, "okhttp3", method = "GET", url = "http://h/$i", state = HttpState.COMPLETE, status = 200)

    /** A socket that stays open (recorded again and again, as its count grows) with requests between its messages. */
    private fun busy(s: NetworkStore, messages: Int): Pair<WsConnectionEntry, List<String>> {
        var ws = socket(s)
        s.upsert(ws)
        val ids = ArrayList<String>()
        repeat(messages) { i ->
            ids += message(s, ws, i).also { s.upsert(it) }.id
            if (i % 100 == 99) { ws = ws.copy(messageCount = i + 1); s.upsert(ws) }
            if (i % 250 == 249) s.upsert(http(s, i))
        }
        s.flush()
        return ws to ids
    }

    private fun params(vararg p: Pair<String, String>) = JsonObject(p.associate { it.first to JsonPrimitive(it.second) })

    /** Every network entry reachable from the store, soft references included. */
    private fun held(root: Any): Int {
        val seen = java.util.IdentityHashMap<Any, Boolean>()
        val todo = ArrayDeque<Any>().apply { add(root) }
        var entries = 0
        while (todo.isNotEmpty()) {
            val o = todo.removeFirst()
            if (seen.put(o, true) != null) continue
            if (o is NetworkEntry) entries++
            when (o) {
                is java.lang.ref.Reference<*> -> o.get()?.let(todo::add)
                is Map<*, *> -> o.entries.forEach { e -> e.key?.let(todo::add); e.value?.let(todo::add) }
                is Iterable<*> -> if (o !is File && o !is java.nio.file.Path) o.forEach { it?.let(todo::add) }
                is Array<*> -> o.forEach { it?.let(todo::add) }
                else -> if (o.javaClass.name.startsWith("io.yamsergey.dta.")) {
                    var c: Class<*>? = o.javaClass
                    while (c != null && c.name.startsWith("io.yamsergey.dta.")) {
                        c.declaredFields.filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) && !it.type.isPrimitive }.forEach { f ->
                            f.isAccessible = true
                            f.get(o)?.let(todo::add)
                        }
                        c = c.superclass
                    }
                }
            }
        }
        return entries
    }

    @Test
    fun `after a socket's pages, a list and a search the store holds no more entries than its window`() {
        val s = store()
        val (ws, ids) = busy(s, 3_000)
        val m = methods(s)
        assertEquals(ids.takeLast(50), m.entry(params("id" to ws.id, "around" to "end", "limit" to "50")).messages!!.map { it.id })
        assertEquals(10, m.list(params("limit" to "10")).entries.size)
        assertEquals(10, m.list(JsonObject(mapOf("limit" to JsonPrimitive(10), "filter" to JsonObject(mapOf("runs" to JsonPrimitive("all")))))).entries.size)
        val kept = held(s)
        assertTrue(kept <= 100, "the store holds $kept entries after three answers over 3,000 messages")
    }

    @Test
    fun `a socket's newest page is read from the end of the journal, not from the whole run`() {
        val s = store()
        val (ws, ids) = busy(s, 3_000)
        val m = methods(s)
        val before = s.linesReadForTest
        val page = m.entry(params("id" to ws.id, "around" to "end", "limit" to "50"))
        val read = s.linesReadForTest - before
        assertEquals(ids.takeLast(50), page.messages!!.map { it.id })
        assertEquals(2_950, page.messagesBefore, "the count of the earlier ones is exact")
        assertTrue(read < 600, "read $read lines for 50 of 3,000 messages")
    }

    /** A screen asks every two seconds: the segments' numbers are read once a segment, not for every entry against every segment. */
    @Test
    fun `a page of rows does not read every segment's name for every entry`() {
        val s = store()
        busy(s, 3_000)
        val m = methods(s)
        val before = s.segmentNamesReadForTest
        assertEquals(500, m.list(params("limit" to "500")).entries.size)
        val read = s.segmentNamesReadForTest - before
        assertTrue(read < 5_000, "read $read segment names for 500 rows")
    }

    /** The reference: the same questions answered over the whole history held as a list. */
    private fun reference(s: NetworkStore, run: Boolean) = NetworkHistoryView(
        entries = { if (run) s.currentRunSnapshot() else s.snapshot() }, byId = s::get, context = methods(s)::context, bodyBytes = { _, _ -> null },
    )

    private fun same(expected: NetworkPage, actual: NetworkPage, what: String) {
        assertEquals(expected.entries, actual.entries, what)
        assertEquals(expected.next, actual.next, what)
        assertEquals(expected.coverage.searched, actual.coverage.searched, what)
    }

    @Test
    fun `lists, pages and a socket's windows are those of the whole history, over earlier runs and updates`() {
        val first = store(1)
        val (oldWs, oldIds) = busy(first, 400)
        first.close(); opened.remove(first)
        val s = store(2)
        val (ws, ids) = busy(s, 700)
        // Updated long after it was first recorded: its place stays, its state is the latest.
        val early = http(s, 9_000).copy(state = HttpState.PENDING, status = null)
        s.upsert(early)
        repeat(200) { s.upsert(message(s, ws, 10_000 + it)) }
        s.upsert(early.copy(state = HttpState.COMPLETE, status = 201))
        s.flush()
        val m = methods(s)
        for (run in listOf("current", "all")) for (order in listOf("newest-first", "oldest-first")) {
            var before: String? = null
            var pages = 0
            do {
                val p = JsonObject(listOfNotNull("limit" to JsonPrimitive(97), "order" to JsonPrimitive(order), before?.let { "before" to JsonPrimitive(it) },
                    "filter" to JsonObject(mapOf("runs" to JsonPrimitive(run)))).toMap())
                val expected = reference(s, run == "current").list(NetworkQuery.parse(p))
                val actual = m.list(p)
                same(expected, actual, "$run $order before $before")
                before = actual.next
            } while (before != null && ++pages < 30)
        }
        for ((id, all, run) in listOf(Triple(ws.id, m.entry(params("id" to ws.id)).messages!!.size, true), Triple(oldWs.id, oldIds.size, false))) {
            assertTrue(all > 0)
            for (around in listOf(null, "end", if (run) ids[300] else oldIds[10])) {
                val expected = reference(s, run).entry(id, around, 40)
                val actual = m.entry(JsonObject(listOfNotNull("id" to JsonPrimitive(id), around?.let { "around" to JsonPrimitive(it) }, "limit" to JsonPrimitive(40)).toMap()))
                assertEquals(expected.messages, actual.messages, "$id around $around")
                assertEquals(expected.messagesBefore, actual.messagesBefore, "$id around $around")
                assertEquals(expected.messagesTruncated, actual.messagesTruncated, "$id around $around")
            }
        }
    }
}
