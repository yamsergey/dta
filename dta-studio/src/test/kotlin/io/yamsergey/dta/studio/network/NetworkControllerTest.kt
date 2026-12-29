package io.yamsergey.dta.studio.network

import io.yamsergey.dta.protocol.network.EntryChange
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import io.yamsergey.dta.protocol.network.NetworkEntryEvent
import io.yamsergey.dta.protocol.ops.ClientKind
import io.yamsergey.dta.studio.ContextController
import io.yamsergey.dta.studio.DaemonSession
import io.yamsergey.dta.testing.TestDaemon
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NetworkControllerTest {
    private val daemon = TestDaemon()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val session = DaemonSession(connect = { daemon.connect(ClientKind.IDE) }, scope = scope)
    private val context = ContextController(session.state, scope)
    private val network = NetworkController(context, scope)

    @AfterTest
    fun tearDown() {
        scope.cancel()
        daemon.close()
    }

    private suspend fun await(check: (NetworkViewState) -> Boolean): NetworkViewState =
        runCatching { withTimeout(5_000) { network.state.first(check) } }.getOrElse {
            error("timed out; network=${network.state.value.let { s -> s.copy(list = io.yamsergey.dta.present.network.LiveList()) to s.list.rows.size }} context=${context.state.value}")
        }

    private fun http(seq: Int, state: HttpState = HttpState.COMPLETE) =
        HttpEntry("r1-1:$seq", "r1-1", 1_700_000_000_000 + seq * 1000L, "okhttp3", method = "GET", url = "https://api.example.com/$seq", state = state, status = if (state == HttpState.COMPLETE) 200 else null)

    private fun NetworkViewState.saysNotRead() = (statements + searchStatements).any { it.code == "device-not-read" }

    private suspend fun settled(check: (NetworkViewState) -> Boolean): NetworkViewState =
        kotlinx.coroutines.withTimeoutOrNull(5_000) { network.state.first(check) } ?: network.state.value

    /** D-426: a stopped app this computer holds nothing of: the list and a search say the history was not read, and the app started lists. */
    @Test
    fun `a stopped app with nothing held says its history was not read, and lists once it runs`() = runBlocking<Unit> {
        daemon.ops.historyFailure = io.yamsergey.dta.daemon.adb.HistoryUnreadException("com.example.shop is not running on emulator-5554; the history it recorded on the device was not read")
        session.start()
        val listed = settled { it.saysNotRead() || it.error != null }
        assertEquals(true to null, listed.saysNotRead() to listed.error, "the list")
        network.setQuery("token")
        val searched = settled { !it.searching && (it.saysNotRead() || it.error != null) && it.find != io.yamsergey.dta.protocol.network.FindState.SEARCHING }
        assertEquals(true to null, searched.saysNotRead() to searched.error, "the search")
        assertEquals(false, searched.searching)
        network.setQuery("")
        daemon.ops.historyFailure = null
        daemon.ops.appEventFlow.emit(io.yamsergey.dta.protocol.ops.AppConnectionEvent("emulator-5554", "com.example.shop", "connected"))
        val back = settled { it.list.rows.size == 3 }
        assertEquals(3 to false, back.list.rows.size to back.saysNotRead())
    }

    /** DELTA15: the app stopped under an open, empty list: the list is asked again and says the device was not read, with no new query. */
    @Test
    fun `an open list says the device was not read as soon as its app ends`() = runBlocking<Unit> {
        daemon.ops.listed = { emptyList() }
        session.start()
        await { it.watching && !it.loading }
        daemon.ops.listScope = daemon.ops.listScope!!.copy(entries = 0, deviceNotRead = true, notRead = "the app is not running: this answer is this computer's copy")
        daemon.ops.appEventFlow.emit(io.yamsergey.dta.protocol.ops.AppConnectionEvent("emulator-5554", "com.example.shop", "ended"))
        val ended = settled { it.saysNotRead() }
        assertEquals(true, ended.saysNotRead(), "the statement, with no query change")
        assertEquals(true to null, ended.watching to ended.error)
    }

    /** DELTA15: the same with nothing held, where the daemon refuses the list: said as not read, not as a failure or as no traffic. */
    @Test
    fun `an open list of an app that ends with nothing held says the history was not read`() = runBlocking<Unit> {
        daemon.ops.listed = { emptyList() }
        session.start()
        await { it.watching && !it.loading }
        daemon.ops.historyFailure = io.yamsergey.dta.daemon.adb.HistoryUnreadException("com.example.shop is not running on emulator-5554; the history it recorded on the device was not read")
        daemon.ops.appEventFlow.emit(io.yamsergey.dta.protocol.ops.AppConnectionEvent("emulator-5554", "com.example.shop", "ended"))
        val ended = settled { it.saysNotRead() || it.error != null }
        assertEquals(true to null, ended.saysNotRead() to ended.error)
    }

    private fun stall() = io.yamsergey.dta.daemon.connection.StalledAppException("the app did not answer at ws://127.0.0.1:1/ (no answer within 10s) — it may be stalled (a debugger breakpoint, a blocked or suspended process); let it run and retry")

    private fun NetworkViewState.hint() = io.yamsergey.dta.studio.toolwindow.NetworkEmptyHint.of(this)

    private val saysEmpty = listOf("No traffic yet", "Nothing matches")

    private fun NetworkViewState.saysStalled() {
        assertEquals(emptyList(), saysEmpty.filter { it in hint() }, "a false empty: ${hint()}")
        assertEquals(true, "may be stalled" in hint() && "retry" in hint(), "the footer: '${hint()}'")
        assertEquals(false, find == io.yamsergey.dta.protocol.network.FindState.SEARCHING || searching, "a spinner: find=$find searching=$searching")
    }

    /** DELTA16: a search was running, the app stalls, and the list and the source switch fail: no empty words, no spinner. */
    @Test
    fun `a stalled app under a search left behind - the list and the switch to All say so`() = runBlocking<Unit> {
        val release = java.util.concurrent.CountDownLatch(1)
        daemon.ops.findWalk = { _, _ -> { _, _ -> release.await(20, java.util.concurrent.TimeUnit.SECONDS); io.yamsergey.dta.protocol.network.FindEnd(null, null) } }
        session.start()
        await { it.watching && !it.loading }
        network.setQuery("token")
        await { it.find == io.yamsergey.dta.protocol.network.FindState.SEARCHING && it.list.rows.isEmpty() }
        daemon.ops.historyFailure = stall()
        network.setQuery("")
        settled { it.error != null && !it.loading }.saysStalled()
        network.chooseSource(io.yamsergey.dta.present.network.ArchiveSessions.EVERYTHING)
        settled { it.archiveOn && it.error != null && !it.loading }.saysStalled()
        release.countDown()
        daemon.ops.historyFailure = null
        daemon.ops.findWalk = null
        daemon.ops.appEventFlow.emit(io.yamsergey.dta.protocol.ops.AppConnectionEvent("emulator-5554", "com.example.shop", "lost"))
        daemon.ops.appEventFlow.emit(io.yamsergey.dta.protocol.ops.AppConnectionEvent("emulator-5554", "com.example.shop", "connected"))
        val back = settled { it.list.rows.size == 3 }
        assertEquals(3 to "", back.list.rows.size to back.hint(), "the app answers again: listed, nothing said")
    }

    /** DELTA16: a search of a stalled app. */
    @Test
    fun `a search of a stalled app says the app did not answer, not that nothing matches`() = runBlocking<Unit> {
        session.start()
        await { it.watching && !it.loading }
        daemon.ops.historyFailure = stall()
        network.setQuery("body:hello")
        settled { it.find == io.yamsergey.dta.protocol.network.FindState.FAILED || (it.error != null && !it.loading) }.saysStalled()
    }

    /** DELTA16 pass 3, as the plugin leg reproduced it: rows listed, the app stalls, a search fails, the query is cleared. */
    @Test
    fun `clearing a search that failed on a stalled app never says there is no traffic`() = runBlocking<Unit> {
        session.start()
        await { it.watching && it.list.rows.size == 3 }
        daemon.ops.historyFailure = stall()
        network.setQuery("body:hello")
        settled { it.find == io.yamsergey.dta.protocol.network.FindState.FAILED }.saysStalled()
        network.setQuery("")
        val cleared = settled { it.line.text.isEmpty() && it.error != null && !it.loading }
        if (cleared.list.rows.isEmpty()) cleared.saysStalled() else assertEquals("", cleared.hint())
        assertEquals(null, cleared.find, "no failed search is left of a line that searches nothing")
    }

    /** DELTA16: rows already listed stay when a source switch fails. */
    @Test
    fun `rows held stay when the switch to All finds the app stalled`() = runBlocking<Unit> {
        session.start()
        await { it.watching && it.list.rows.size == 3 }
        daemon.ops.historyFailure = stall()
        network.chooseSource(io.yamsergey.dta.present.network.ArchiveSessions.EVERYTHING)
        val failed = settled { it.archiveOn && it.error != null && !it.loading }
        assertEquals(3 to "", failed.list.rows.size to failed.hint())
    }

    /** DELTA16: an open, empty list of an app that stalls under it: nothing is asked, so the lost link says it. */
    @Test
    fun `an open empty list of an app that stalls says it did not answer, until it answers again`() = runBlocking<Unit> {
        val rows = daemon.ops.listed
        daemon.ops.listed = { emptyList() }
        session.start()
        await { it.watching && !it.loading }
        fun event(state: String) = io.yamsergey.dta.protocol.ops.AppConnectionEvent("emulator-5554", "com.example.shop", state)
        daemon.ops.appEventFlow.emit(event("lost"))
        settled { it.unread != null }.saysStalled()
        daemon.ops.listed = rows
        daemon.ops.appEventFlow.emit(event("connected"))
        val back = settled { it.list.rows.size == 3 }
        assertEquals(3 to "", back.list.rows.size to back.hint())
    }

    private fun NetworkViewState.counter() = io.yamsergey.dta.studio.toolwindow.NetworkEmptyHint.counter(this)

    /** The words that claim the read ended and found nothing. */
    private fun NetworkViewState.claimsNothing() = listOf(hint(), counter()).filter { w -> (saysEmpty + "No matches").any { it in w } }

    /** A search that finds nothing, held in flight until [release]. */
    private fun heldSearch(release: java.util.concurrent.CountDownLatch) {
        daemon.ops.findWalk = { _, _ -> { _, _ -> release.await(20, java.util.concurrent.TimeUnit.SECONDS); io.yamsergey.dta.protocol.network.FindEnd(null, null) } }
    }

    /** DELTA17: while the search runs, nothing is claimed; when it ends with 0, it is. */
    @Test
    fun `a search in flight with nothing found yet never says nothing matches`() = runBlocking<Unit> {
        val release = java.util.concurrent.CountDownLatch(1)
        heldSearch(release)
        session.start()
        await { it.watching && !it.loading }
        network.setQuery("body:hello")
        val running = await { it.find == io.yamsergey.dta.protocol.network.FindState.SEARCHING && !it.loading && it.list.rows.isEmpty() }
        assertEquals(emptyList(), running.claimsNothing())
        release.countDown()
        val done = await { it.find == io.yamsergey.dta.protocol.network.FindState.DONE }
        assertEquals("Nothing matches these filters." to "No matches", done.hint() to done.counter(), "ended with 0: now it is true")
    }

    /** DELTA17: a stopped search did not end: nothing is claimed. */
    @Test
    fun `a search stopped with nothing found does not say nothing matches`() = runBlocking<Unit> {
        val release = java.util.concurrent.CountDownLatch(1)
        heldSearch(release)
        session.start()
        await { it.watching && !it.loading }
        network.setQuery("body:hello")
        await { it.find == io.yamsergey.dta.protocol.network.FindState.SEARCHING && !it.loading && it.list.rows.isEmpty() }
        network.stopSearch()
        val stopped = network.state.value
        release.countDown()
        assertEquals(emptyList(), stopped.claimsNothing())
    }

    /** DELTA17: the counter beside the field after a failed search. */
    @Test
    fun `the counter of a failed search does not say no matches`() = runBlocking<Unit> {
        session.start()
        await { it.watching && !it.loading }
        daemon.ops.historyFailure = stall()
        network.setQuery("body:hello")
        val failed = settled { it.find == io.yamsergey.dta.protocol.network.FindState.FAILED }
        assertEquals("", failed.counter())
        assertEquals(emptyList(), failed.claimsNothing())
    }

    /** DELTA17: a list being read for another filter claims nothing from the moment it is asked. */
    @Test
    fun `a filtered list being read again does not say nothing matches meanwhile`() = runBlocking<Unit> {
        daemon.ops.listed = { emptyList() }
        session.start()
        await { it.watching && !it.loading }
        network.setQuery("status:500")
        await { it.watching && !it.loading && it.hint() == "Nothing matches these filters." }
        network.setKind(io.yamsergey.dta.present.network.KindChoice.HTTP)
        val asked = network.state.value
        assertEquals(emptyList(), asked.claimsNothing())
    }

    private val pausedWords = "The app is paused (frozen by the system): its history was not read. Open the app and ask again"

    private val pausedSays = "the app is paused (frozen by the system): the history it recorded on the device was not read. Open the app and ask again"

    private suspend fun says(state: String) = daemon.ops.appEventFlow.emit(io.yamsergey.dta.protocol.ops.AppConnectionEvent("emulator-5554", "com.example.shop", state))

    private fun NetworkViewState.marksSaid() = (statements + searchStatements).filter { it.code == "device-not-read" }.map { it.word to it.detail }.distinct()

    /** The app is said paused, in the footer and by the mark, and nothing else is claimed. */
    private fun NetworkViewState.saysPaused() {
        assertEquals(pausedWords, hint())
        assertEquals(listOf("app paused" to pausedSays), marksSaid())
        assertEquals(false, "No match" in counter(), counter())
    }

    private suspend fun emptyOpenList(all: Boolean = false) {
        daemon.ops.listed = { emptyList() }
        session.start()
        await { it.watching && !it.loading }
        if (all) {
            network.chooseSource(io.yamsergey.dta.present.network.ArchiveSessions.EVERYTHING)
            await { it.archiveOn && it.watching && !it.loading }
        }
    }

    private suspend fun resumedListsAgain(state: String) {
        val rows = daemon.ops.entries
        daemon.ops.listed = { rows }
        says(state)
        val back = settled { it.list.rows.size == 3 && it.watching && !it.loading }
        assertEquals(Triple(3, "", emptyList<Pair<String?, String?>>()), Triple(back.list.rows.size, back.hint(), back.marksSaid()))
    }

    /** The user's decision: an open list says paused the moment the daemon does, and is live again when the app is. */
    @Test
    fun `an open empty list says paused at once, and lists again when the app resumes`() = runBlocking<Unit> {
        emptyOpenList()
        says("paused")
        settled { it.marksSaid().isNotEmpty() }.saysPaused()
        resumedListsAgain("resumed")
    }

    @Test
    fun `the same under the source All, until the app is connected again`() = runBlocking<Unit> {
        emptyOpenList(all = true)
        says("paused")
        settled { it.marksSaid().isNotEmpty() }.saysPaused()
        resumedListsAgain("connected")
    }

    @Test
    fun `rows held stay under a pause, marked paused`() = runBlocking<Unit> {
        session.start()
        await { it.watching && it.list.rows.size == 3 }
        says("paused")
        val paused = settled { it.marksSaid().isNotEmpty() }
        assertEquals(3 to "", paused.list.rows.size to paused.hint())
        assertEquals(listOf("app paused" to pausedSays), paused.marksSaid())
    }

    @Test
    fun `the newest of paused, lost and ended wins`() = runBlocking<Unit> {
        emptyOpenList()
        says("paused")
        settled { it.marksSaid().isNotEmpty() }.saysPaused()
        says("lost")
        val lost = settled { "may be stalled" in it.hint() }
        lost.saysStalled()
        assertEquals(emptyList(), lost.marksSaid(), "no paused mark of an app that does not answer")
        says("paused")
        settled { it.hint() == pausedWords }.saysPaused()
        daemon.ops.listScope = daemon.ops.listScope!!.copy(entries = 0, deviceNotRead = true)
        says("ended")
        val ended = settled { s -> s.marksSaid().any { it.first == "app not running" } }
        assertEquals("Not running: its device history was not read. Start it, or read it with DTA on the device.", ended.hint())
        assertEquals(listOf("app not running"), ended.marksSaid().map { it.first })
    }

    /** A search that ended with nothing before the pause: nothing is claimed of the history a paused app holds. */
    @Test
    fun `a paused app's empty search says paused, not that nothing matches`() = runBlocking<Unit> {
        daemon.ops.findWalk = { _, _ -> { _, _ -> io.yamsergey.dta.protocol.network.FindEnd(null, null) } }
        emptyOpenList()
        network.setQuery("body:hello")
        await { it.find == io.yamsergey.dta.protocol.network.FindState.DONE }
        says("paused")
        val paused = settled { it.marksSaid().isNotEmpty() }
        paused.saysPaused()
        assertEquals("", paused.counter())
    }

    /** Paused while a search runs: the footer under the list says paused, never only that it is loading. */
    @Test
    fun `a pause during a search says paused, and the search's end leaves no Searching`() = runBlocking<Unit> {
        val release = java.util.concurrent.CountDownLatch(1)
        heldSearch(release)
        emptyOpenList()
        network.setQuery("body:hello")
        await { it.find == io.yamsergey.dta.protocol.network.FindState.SEARCHING && !it.loading }
        says("paused")
        settled { it.marksSaid().isNotEmpty() }.saysPaused()
        release.countDown()
        val done = settled { it.find == io.yamsergey.dta.protocol.network.FindState.DONE }
        done.saysPaused()
        assertEquals(false to "", done.searching to done.counter())
    }

    @Test
    fun `loads the newest page, then follows live entries and updates in place`() = runBlocking<Unit> {
        session.start()
        val loaded = await { it.list.rows.size == 3 && it.watching }
        assertEquals(500, daemon.ops.queries.last().second.limit)
        daemon.ops.events.emit(NetworkEntryEvent(http(10, HttpState.PENDING), EntryChange.CREATED))
        await { it.list.rows.last().id == "r1-1:10" }
        daemon.ops.events.emit(NetworkEntryEvent(http(10), EntryChange.UPDATED))
        val updated = await { it.list.rows.last().entry["state"] == JsonPrimitive("complete") }
        assertEquals(4, updated.list.rows.size)
    }

    /** D-190: history deleted behind the list's back: the rows the daemon no longer lists leave the plugin's list too. */
    @Test
    fun `rows the daemon no longer lists leave the list when history was deleted`() = runBlocking<Unit> {
        val all = daemon.ops.listed
        session.start()
        await { it.list.rows.size == 3 && it.watching }
        daemon.ops.listed = { q -> all(q).drop(1) }
        network.historyDeleted()
        val after = await { it.list.rows.size == 2 }
        assertEquals(2, after.list.rows.size)
    }

    /**
     * 070 (EAP .133 on another machine): a list the daemon abandoned for a newer query of the tab
     * said «SupersededException: superseded by a newer query of view …» and ended the live list.
     * Its answer is not needed: nothing is said.
     */
    @Test
    fun `a list abandoned for a newer query of the tab is not an error`() = runBlocking<Unit> {
        val entries = daemon.ops.listed
        var first = true
        daemon.ops.listed = { q -> if (first) { first = false; throw io.yamsergey.dta.daemon.network.HostIndex.SupersededException(NetworkController.VIEW) } else entries(q) }
        session.start()
        until { !first }
        kotlinx.coroutines.delay(300)
        assertEquals(null, network.state.value.error, "nothing said for an answer nobody needs")
    }

    @Test
    fun `reveal leaves an archive scope and selects the entry (from the Timeline tab)`() = runBlocking<Unit> {
        session.start()
        await { it.list.rows.size == 3 && it.watching }
        network.setArchive("all")
        await { it.archive == "all" }
        network.reveal("r1-1:2")
        val s = await { it.archive == null && it.list.selectedId == "r1-1:2" }
        assertEquals("r1-1:2", s.list.selectedId)
    }

    /** A walk that finds r1-1:2 at once and ends only when [release] is counted down: the stream's slow tail (a loaded runner makes the same gap). */
    private fun gatedWalk(release: java.util.concurrent.CountDownLatch): (io.yamsergey.dta.protocol.network.NetworkQuery, Int?) -> (io.yamsergey.dta.protocol.network.PatternStop, (io.yamsergey.dta.protocol.network.FoundItem) -> Unit) -> io.yamsergey.dta.protocol.network.FindEnd = { query, _ ->
        { _, onItem ->
            daemon.ops.queries += "app" to query
            daemon.ops.searches += query
            onItem(io.yamsergey.dta.protocol.network.FoundItem(http(2), listOf(io.yamsergey.dta.protocol.network.SearchHit("r1-1:2", io.yamsergey.dta.protocol.network.SearchPlace.URL, "api", 8, 11, io.yamsergey.dta.protocol.network.Fuzzy.Excerpt("api", 0, 3)))))
            release.await()
            io.yamsergey.dta.protocol.network.FindEnd(null, null)
        }
    }

    private suspend fun until(check: () -> Boolean) = withTimeout(5_000) { while (!check()) kotlinx.coroutines.delay(20) }

    @Test
    fun `the query line is the list's query, search words list only the matches (040, 041, 043)`() = runBlocking<Unit> {
        session.start()
        await { it.list.rows.size == 3 && it.watching }
        network.setQuery("status:4xx")
        until { daemon.ops.queries.any { it.second.q == "status:4xx" } }
        assertTrue(daemon.ops.searches.isEmpty(), "no search words, no search")
        daemon.ops.searchHits = listOf(io.yamsergey.dta.protocol.network.EntryHits("r1-1:2", 0, listOf(
            io.yamsergey.dta.protocol.network.SearchHit("r1-1:2", io.yamsergey.dta.protocol.network.SearchPlace.URL, "api", 8, 11, io.yamsergey.dta.protocol.network.Fuzzy.Excerpt("api", 0, 3)),
        )))
        network.setQuery("status:4xx api")
        until { daemon.ops.searches.any { it.q == "status:4xx api" } }
        // The hit comes before the stream ends ("– / 1 loaded" until then, D-167): the label is read once it has ended.
        val hit = await { it.hits.total == 1 && !it.hits.more }
        assertEquals("– / 1", hit.hits.label)
        // Feature 041: only the matches are listed — the words are the list's query.
        until { daemon.ops.queries.last().second.q == "status:4xx api" }
        assertEquals(false, daemon.ops.queries.last().second.allRows)
        network.setQuery("status:4xx api")
        await { it.hits.total == 1 && !it.hits.more }
        network.nextHit()
        val selected = await { it.list.selectedId == "r1-1:2" }
        assertEquals("1 / 1", selected.hits.label)
        network.setQuery("")
        until { daemon.ops.queries.last().second.q == null }
        await { it.hits.total == 0 }
    }

    /**
     * D-167: the hit of a streamed search arrives before the search ends; until then the label says "loaded"
     * (more rows may still bring hits). A test that reads the label right after the first hit raced the end of the stream.
     */
    @Test
    fun `a hit found while the search goes on says loaded until the search ends (071)`() = runBlocking<Unit> {
        val release = java.util.concurrent.CountDownLatch(1)
        daemon.ops.findWalk = gatedWalk(release)
        session.start()
        await { it.list.rows.size == 3 && it.watching }
        network.setQuery("api")
        val mid = await { it.hits.total == 1 }
        assertEquals("– / 1 loaded", mid.hits.label)
        release.countDown()
        val done = await { it.hits.total == 1 && !it.hits.more }
        assertEquals("– / 1", done.hits.label)
        network.nextHit()
        val selected = await { it.list.selectedId == "r1-1:2" }
        assertEquals("1 / 1", selected.hits.label)
    }

    @Test
    fun `a query that leaves the selection out clears it quietly, live matches keep it (042)`() = runBlocking<Unit> {
        session.start()
        await { it.list.rows.size == 3 && it.watching }
        daemon.ops.listed = { q -> if (q.q == "cart") daemon.ops.entries.filter { it.id == "r1-1:2" } else daemon.ops.entries }
        network.list(io.yamsergey.dta.present.network.LiveEvent.Selected("r1-1:1"))
        network.setQuery("cart")
        val quiet = await { it.list.rows.size == 1 }
        assertEquals(null to false, quiet.list.selectedId to quiet.list.selectedGone)
        network.list(io.yamsergey.dta.present.network.LiveEvent.Selected("r1-1:2"))
        val lists = daemon.ops.queries.size
        daemon.ops.events.emit(NetworkEntryEvent(http(10), EntryChange.CREATED))
        until { daemon.ops.queries.size > lists }
        kotlinx.coroutines.delay(200)
        val kept = network.state.value
        assertEquals("r1-1:2" to false, kept.list.selectedId to kept.list.selectedGone)
    }

    @Test
    fun `typed search words, matches arriving faster than the settle time still show while traffic goes on`() = runBlocking<Unit> {
        session.start()
        await { it.list.rows.size == 3 && it.watching }
        val arrived = java.util.concurrent.CopyOnWriteArrayList<HttpEntry>()
        daemon.ops.listed = { q -> if (q.q == "api") daemon.ops.entries + arrived else daemon.ops.entries }
        network.setQuery("api")
        until { daemon.ops.queries.any { it.second.q == "api" } }
        await { it.list.rows.size == 3 }
        // A socket sending every 300 ms: never a whole second without traffic.
        val traffic = launch(Dispatchers.IO) {
            var seq = 100
            while (true) {
                val e = http(seq++)
                arrived += e
                daemon.ops.events.emit(NetworkEntryEvent(e, EntryChange.CREATED))
                kotlinx.coroutines.delay(300)
            }
        }
        try {
            val s = runCatching { withTimeout(4_000) { network.state.first { it.list.rows.size > 3 } } }.getOrNull()
            assertTrue(s != null, "no new match listed while traffic kept arriving: ${network.state.value.list.rows.size} rows")
        } finally {
            traffic.cancel()
        }
    }

    private fun hit(id: String) = io.yamsergey.dta.protocol.network.SearchHit(id, io.yamsergey.dta.protocol.network.SearchPlace.URL, "api", 8, 11, io.yamsergey.dta.protocol.network.Fuzzy.Excerpt("api", 0, 3))

    @Test
    fun `with live decisions, matches join and hits grow while traffic goes on, and nothing is listed again (067)`() = runBlocking<Unit> {
        daemon.ops.decide = { q, e -> io.yamsergey.dta.protocol.network.EntryDecision(true, hits = if (q.q?.contains("api") == true) listOf(hit(e.id)) else null) to false }
        session.start()
        await { it.list.rows.size == 3 && it.watching }
        network.setQuery("api")
        until { daemon.ops.queries.any { it.second.q == "api" } }
        await { it.list.rows.size == 3 && it.watching }
        until { daemon.ops.searches.any { it.q == "api" } }
        await { !it.searching }
        val lists = daemon.ops.queries.size
        repeat(10) { daemon.ops.events.emit(NetworkEntryEvent(http(100 + it), EntryChange.CREATED)) }
        val s = await { it.list.rows.size == 13 }
        assertEquals(10, s.hits.total, "each decision's hits are counted")
        kotlinx.coroutines.delay(1_500)
        assertEquals(lists, daemon.ops.queries.size, "no list asked again for live traffic")
        assertTrue(daemon.ops.views.all { it?.endsWith(":network-tab") == true }, "the tab lists as its live view: ${daemon.ops.views}")
    }

    @Test
    fun `new search words say Searching at once, never No matches before the search starts`() = runBlocking<Unit> {
        pagedHistory(listOf(3, 2, 1), firstPage = 3)
        session.start()
        await { it.list.rows.size == 3 && it.watching }
        network.setQuery("api")
        network.state.value.let { assertTrue(it.searching && it.hits.total == 0, "searching from the moment the words change: ${it.searching} ${it.hits.label}") }
        await { it.hits.total == 3 && !it.searching }
        // The new words' list is slow: all the while it loads (the old subscription cancelled), the line says Searching.
        val slow = daemon.ops.listed
        daemon.ops.listed = { q -> if (q.q?.contains("other") == true) Thread.sleep(800); slow(q) }
        network.setQuery("api other")
        network.state.value.let { assertTrue(it.searching && it.hits.total == 0, "the old words' hits are not shown for the new ones: ${it.hits.label}") }
        kotlinx.coroutines.delay(500)
        network.state.value.let { assertTrue(it.searching, "still searching while the new list loads, not No matches") }
        await { !it.searching }
        network.setQuery("")
        assertTrue(!network.state.value.searching, "no words, no search")
    }

    @Test
    fun `a search reaches the oldest loaded row though newer matches arrived since the list loaded (070)`() = runBlocking<Unit> {
        val listed = listOf(3, 2, 1)
        // The history the search reads already holds 5 and 4, newer than the rows listed.
        val history = listOf(5, 4, 3, 2, 1)
        daemon.ops.listed = { _ -> listed.map { http(it) } }
        daemon.ops.searchPage = { q ->
            val from = q.before?.removePrefix("s")?.toInt() ?: 0
            val slice = history.drop(from).take(q.limit)
            io.yamsergey.dta.protocol.network.SearchPage(
                slice.map { io.yamsergey.dta.protocol.network.EntryHits("r1-1:$it", 1_700_000_000_000 + it * 1000L, listOf(hit("r1-1:$it"))) },
                next = if (from + slice.size < history.size) "s${from + slice.size}" else null,
            )
        }
        session.start()
        await { it.list.rows.size == 3 && it.watching }
        network.setQuery("api")
        val s = await { !it.searching && it.hits.total > 0 }
        assertEquals(listOf("r1-1:1", "r1-1:2", "r1-1:3"), s.hits.entries.map { it.id }.sorted(), "every loaded row has its hits")
    }

    /** D-022: Load older (the row above the list, or scrolling to its top) joins the next page under the loaded rows, once. */
    @Test
    fun `load older joins the next page without gap, one page at a time, live (D-022)`() = runBlocking<Unit> {
        pagedHistory(listOf(3, 2, 1, -1, -2), firstPage = 3)
        session.start()
        val first = await { it.list.rows.size == 3 && it.watching }
        assertEquals("l3", first.list.older)
        // The row and the scroll to the top may both ask: one page is loaded, not two.
        network.loadOlder(); network.loadOlder()
        val s = await { it.list.rows.size == 5 && !it.loadingOlder }
        assertEquals(listOf(-2, -1, 1, 2, 3).map { "r1-1:$it" }, s.list.rows.map { it.id }, "oldest to newest, no gap, no duplicate")
        assertEquals(null, s.list.older, "everything is loaded")
        assertEquals(1, daemon.ops.queries.count { it.second.before == "l3" }, "one page asked: ${daemon.ops.queries.map { it.second.before }}")
        assertEquals(null, s.error)
        assertTrue(s.watching, "the list stays live")
        network.loadOlder()
        kotlinx.coroutines.delay(200)
        assertEquals(1, daemon.ops.queries.count { it.second.before != null }, "nothing older to load")
    }

    /**
     * D-023: the selected entry's detail follows it live — its own updates, and a connection's new
     * messages, are a new revision of the selection (the detail reads it again); other traffic is not.
     */
    @Test
    fun `the selection's revision follows its live updates and its socket's messages, nothing else (D-023)`() = runBlocking<Unit> {
        val socket = io.yamsergey.dta.protocol.network.WsConnectionEntry("r1-1:7", "r1-1", 1_700_000_003_000, "okhttp3-ws", url = "ws://127.0.0.1:8098/ws", state = io.yamsergey.dta.protocol.network.WsState.OPEN, messageCount = 26)
        daemon.ops.listed = { daemon.ops.entries + listOf<io.yamsergey.dta.protocol.network.NetworkEntry>(socket) }
        session.start()
        await { it.list.rows.size == 4 && it.watching }
        network.list(io.yamsergey.dta.present.network.LiveEvent.Selected("r1-1:7"))
        val r0 = await { it.list.selectedId == "r1-1:7" }.selectedRevision
        daemon.ops.events.emit(NetworkEntryEvent(http(20), EntryChange.CREATED))
        await { it.list.rows.any { r -> r.id == "r1-1:20" } }
        assertEquals(r0, network.state.value.selectedRevision, "other traffic is not the selection's")
        val message = io.yamsergey.dta.protocol.network.WsMessageEntry("r1-1:21", "r1-1", 1_700_000_004_000, "okhttp3-ws", connectionId = "r1-1:7",
            direction = io.yamsergey.dta.protocol.network.Direction.IN, opcode = io.yamsergey.dta.protocol.network.MessageOpcode.TEXT,
            payload = io.yamsergey.dta.protocol.network.BodyInfo(io.yamsergey.dta.protocol.network.BodyPart.MESSAGE, 43, completeness = io.yamsergey.dta.protocol.network.Completeness.COMPLETE))
        daemon.ops.events.emit(NetworkEntryEvent(message, EntryChange.CREATED))
        val r1 = await { it.selectedRevision > r0 }.selectedRevision
        daemon.ops.events.emit(NetworkEntryEvent(socket.copy(state = io.yamsergey.dta.protocol.network.WsState.FAILED, closedAtMs = 1_700_000_065_000, failure = "java.io.EOFException", messageCount = 33), EntryChange.UPDATED))
        val s = await { it.selectedRevision > r1 }
        assertEquals("failed", (s.list.selected!!.entry["state"] as JsonPrimitive).content)
        assertEquals(null, s.error)
        assertTrue(s.watching)
    }

    /** D-024, spec 081: the script control shows the network scripts that are on, and Stop turns them all off (they stay listed); none, nothing shown. */
    @Test
    fun `the network scripts that are on are the view's state, and Stop turns them off (D-024)`() = runBlocking<Unit> {
        network.scriptPollMs = 50
        session.start()
        await { it.list.rows.size == 3 && it.watching }
        assertEquals(emptyList(), network.state.value.scripts, "no script, no control")
        val user = io.yamsergey.dta.protocol.network.ScriptInfo(id = "abc123def456", name = "auth.js", installedAtMs = 1L,
            handlers = listOf(io.yamsergey.dta.protocol.network.ScriptHandler.entries.first()), invocations = 4, changes = 2)
        val off = io.yamsergey.dta.protocol.network.ScriptInfo(id = "idle00000000", name = "idle.js", enabled = false)
        daemon.ops.scripts = listOf(user, off)
        val on = await { it.scripts.isNotEmpty() }
        assertEquals(listOf("abc123def456"), on.scripts.map { it.id }, "only the scripts that are on")
        assertEquals(2, on.scripts.single().changes)
        network.stopScript()
        val stopped = await { it.scripts.isEmpty() }
        assertEquals(null, stopped.error)
        assertTrue(stopped.watching, "the list stays live")
        assertEquals(listOf(false, false), daemon.ops.scripts.map { it.enabled }, "turned off at the app, still listed")
    }

    /** A history of [ids] newest first that match "api"; the list pages after [firstPage] rows, the search by its limit. */
    private fun pagedHistory(ids: List<Int>, firstPage: Int) {
        val byId = ids.associateWith { http(it) }
        daemon.ops.listed = { q ->
            val from = q.before?.removePrefix("l")?.toInt() ?: 0
            ids.drop(from).take(if (q.before == null) firstPage else q.limit).map { byId.getValue(it) }
        }
        daemon.ops.listNext = { q -> if (q.before == null && ids.size > firstPage) "l$firstPage" else null }
        daemon.ops.listHits = { q, page -> if (q.q?.contains("api") == true) page.associate { it.id to listOf(hit(it.id)) } else null }
        daemon.ops.searchPage = { q ->
            val from = q.before?.removePrefix("s")?.toInt() ?: 0
            val slice = ids.drop(from).take(q.limit)
            io.yamsergey.dta.protocol.network.SearchPage(
                slice.map { io.yamsergey.dta.protocol.network.EntryHits("r1-1:$it", 0, listOf(hit("r1-1:$it"))) },
                next = if (from + slice.size < ids.size) "s${from + slice.size}" else null,
            )
        }
    }

    // Feature 071: the 070 tests of hits paged with the loaded rows (search pages, older pages bringing hits,
    // Next past the last loading a page) are replaced by the streamed search: SearchStreamControllerTest.

    @Test
    fun `an entry that stops matching leaves the list (067)`() = runBlocking<Unit> {
        daemon.ops.decide = { _, e -> if (e.id == "r1-1:2") io.yamsergey.dta.protocol.network.EntryDecision(false) to true else io.yamsergey.dta.protocol.network.EntryDecision(true) to false }
        session.start()
        await { it.list.rows.size == 3 && it.watching }
        daemon.ops.events.emit(NetworkEntryEvent(http(2), EntryChange.UPDATED))
        val s = await { it.list.rows.size == 2 }
        assertTrue(s.list.rows.none { it.id == "r1-1:2" })
    }

    @Test
    fun `a line with problems changes nothing but says what is wrong (040)`() = runBlocking<Unit> {
        session.start()
        await { it.list.rows.size == 3 && it.watching }
        val lists = daemon.ops.queries.size
        network.setQuery("stats:4xx")
        val s = await { it.line.text == "stats:4xx" }
        assertTrue(s.line.parsed.problems.single().message.contains("did you mean status:"))
        kotlinx.coroutines.delay(200)
        assertEquals(lists, daemon.ops.queries.size)
    }

    /**
     * D-021: an invalid line keeps the list of the last valid query, live and without an error; the
     * kind switch applies to that query — the invalid one never reaches the daemon.
     */
    @Test
    fun `an invalid line keeps the last valid query live, and a kind switch applies to it (D-021)`() = runBlocking<Unit> {
        session.start()
        await { it.list.rows.size == 3 && it.watching }
        network.setQuery("url:example")
        until { daemon.ops.queries.any { it.second.q == "url:example" } }
        await { it.watching && it.applied.text == "url:example" }
        network.setQuery("url:example status:abc")
        val bad = await { it.line.text == "url:example status:abc" }
        assertEquals("url:example", bad.applied.text, "the list keeps the last valid query")
        assertTrue(bad.line.parsed.problems.isNotEmpty())
        network.setKind(io.yamsergey.dta.present.network.KindChoice.HTTP)
        until { daemon.ops.queries.any { it.second.q == "http url:example" } }
        val s = await { it.watching && it.kind == io.yamsergey.dta.present.network.KindChoice.HTTP && !it.loading }
        assertEquals(null, s.error)
        assertEquals(3, s.list.rows.size, "the last valid query's rows")
        assertTrue(daemon.ops.queries.none { it.second.q?.contains("abc") == true }, "the invalid line never reached the daemon: ${daemon.ops.queries.map { it.second.q }}")
        assertTrue(daemon.ops.searches.none { it.q?.contains("abc") == true })
        assertEquals("url:example status:abc", s.line.text, "the field keeps what was typed")
    }

    @Test
    fun `the kind switch queries WebSocket traffic only, then everything again, and stays out of the line (043)`() = runBlocking<Unit> {
        session.start()
        await { it.list.rows.size == 3 }
        network.setKind(io.yamsergey.dta.present.network.KindChoice.WEBSOCKET)
        until { daemon.ops.queries.any { it.second.q == "ws" } }
        assertEquals("", network.state.value.line.text)
        network.setKind(io.yamsergey.dta.present.network.KindChoice.ALL)
        until { daemon.ops.queries.last().second.q == null }
    }

    @Test
    fun `Enter saves the line's filters, the search word stays, the list asks with what is left (043)`() = runBlocking<Unit> {
        session.start()
        await { it.list.rows.size == 3 && it.watching }
        network.setQuery("-host:t.example.test status:2xx ACME")
        // D-183: the daemon records a query when its walk begins, so a walk of the line typed before Enter, begun late on a loaded
        // runner, is recorded after the one that asks with what is left: "the last query" is not the newest one. Asked at all, after Enter.
        val asked = daemon.ops.queries.size
        assertTrue(network.commitLine("-host:t.example.test status:2xx ACME"))
        val saved = await { it.saved.saved == listOf("-host:t.example.test", "status:2xx") }
        assertEquals("ACME", saved.line.text)
        assertEquals(listOf("-host:t.example.test", "status:2xx"), daemon.ops.savedWords.toList())
        until { daemon.ops.queries.drop(asked).any { it.second.q == "ACME" } }
        assertEquals(false, network.commitLine("ACME"), "only search words: nothing to save")
    }

    @Test
    fun `removing a chip, editing one, and another client's change (043)`() = runBlocking<Unit> {
        daemon.ops.savedWords += listOf("-url:/a", "status:2xx")
        session.start()
        await { it.saved.saved.size == 2 }
        network.removeSaved("-url:/a")
        await { it.saved.saved == listOf("status:2xx") }
        network.editSaved("status:2xx")
        val edited = await { it.saved.saved.isEmpty() }
        assertEquals("status:2xx", edited.line.text)
        daemon.ops.savedWords += "-url:/b"
        withTimeout(8_000) { network.state.first { it.saved.saved == listOf("-url:/b") } }
    }

    @Test
    fun `after the daemon is replaced the saved filters still follow it`() = runBlocking<Unit> {
        session.start()
        await { it.list.rows.size == 3 && it.watching }
        val other = daemon.connect(ClientKind.CLI).client
        other.request(io.yamsergey.dta.protocol.ops.DaemonMethods.REPLACE, io.yamsergey.dta.client.DaemonClient.replaceParams(io.yamsergey.dta.protocol.ops.VersionIdentity("0.1.0", "2026-12-31T00:00:00Z", 1)))
        until { (session.state.value as? DaemonSession.State.Connected)?.statements?.any { "replaced" in it } == true }
        await { it.list.rows.size == 3 && it.watching }
        daemon.ops.savedWords += "-url:/after"
        withTimeout(8_000) { network.state.first { it.saved.saved == listOf("-url:/after") } }
    }

    /**
     * D-083: with no daemon (stopped, a version conflict) the tab is not watching anything: it shows nothing of the run
     * it showed before (rows, "N in this run", the restart banner, "No traffic yet"), not as if it were still live.
     */
    @Test
    fun `with the daemon stopped the tab keeps nothing of the live run (D-083)`() = runBlocking<Unit> {
        session.start()
        val live = await { it.list.rows.size == 3 && it.watching }
        assertTrue(live.online, "connected: online")
        daemon.server.stop("stopped by a client (cli)")
        until { session.state.value is DaemonSession.State.Failed }
        val stopped = await { !it.watching && it.list.rows.isEmpty() }
        assertTrue(!stopped.online, "stopped: not online")
        assertEquals(emptyList(), stopped.list.rows.map { it.id }, "no rows of the run shown before")
        assertEquals(null, stopped.scope, "no caption scope (N in this run)")
        assertEquals(null, stopped.restart, "no restart banner")
        assertEquals(emptyList(), stopped.statements, "no statements about the old list")
        assertTrue(!stopped.watching && !stopped.loading, "$stopped")
    }

    /**
     * D-085 (gate 7): the daemon stores an entry, then tells its watchers; a list read in between already counts it in
     * its scope and lists it. Its live event, handled after the list, must not count it again ("2 entries in this run"
     * with one row, the daemon saying 1). A new entry still counts.
     */
    @Test
    fun `an entry the list already counted is not counted again when its event comes after (D-085)`() = runBlocking<Unit> {
        session.start()
        await { it.list.rows.size == 3 && it.watching && it.scope?.run?.entries == 3L }
        daemon.ops.events.emit(NetworkEntryEvent(daemon.ops.entries[2], EntryChange.CREATED))
        kotlinx.coroutines.delay(500)
        assertEquals(3L, network.state.value.scope!!.run!!.entries, "the listed entry's late event")
        daemon.ops.listScope = daemon.ops.listScope!!.copy(entries = 4, run = daemon.ops.listScope!!.run!!.copy(entries = 4))
        daemon.ops.events.emit(NetworkEntryEvent(http(10), EntryChange.CREATED))
        val grown = await { it.list.rows.size == 4 && it.scope?.run?.entries == 4L }
        assertEquals(4L, grown.scope!!.run!!.entries, "a new entry counts")
        assertEquals(4L, grown.scope!!.entries)
    }

    /**
     * D-085: the plugin and its daemon are one build: a new entry's event without the run's size (runEntries) is a protocol
     * error, said as one; nothing is guessed (no +1).
     */
    @Test
    fun `a new entry's event without the run's size is a protocol error, not a guess (D-085)`() = runBlocking<Unit> {
        session.start()
        await { it.list.rows.size == 3 && it.watching && it.scope?.run?.entries == 3L }
        daemon.ops.runEntries = { null }
        daemon.ops.events.emit(NetworkEntryEvent(http(10), EntryChange.CREATED))
        val said = withTimeout(5_000) { network.state.first { it.error != null } }
        assertTrue("runEntries" in said.error!!, said.error)
        assertEquals(3L, said.scope!!.run!!.entries, "not counted by guess")
    }

    @Test
    fun `a clear by another client empties the list and says who cleared it`() = runBlocking<Unit> {
        session.start()
        await { it.list.rows.size == 3 && it.watching }
        // A cleared history lists nothing: the tab reads the list again after a clear, and a fake still listing
        // three rows put them back before a slow runner saw the empty list (CI run 50291142083).
        daemon.ops.listed = { emptyList() }
        daemon.connect(ClientKind.CLI).client.call("network.clear", kotlinx.serialization.json.JsonObject(mapOf(
            "device" to JsonPrimitive("emulator-5554"), "app" to JsonPrimitive("com.example.shop"),
        )))
        val cleared = await { it.list.rows.isEmpty() }
        assertTrue(cleared.statements.any { it.detail == "History cleared by cli: 3 entries removed." }, "${cleared.statements}")
    }

    /** D-057 (042 US3): after a clear the selected entry is still shown, called no longer in the list, and the caption's count is the daemon's again. */
    @Test
    fun `after a clear the selection says no longer in the list and the scope is read again (D-057)`() = runBlocking<Unit> {
        session.start()
        val loaded = await { it.list.rows.size == 3 && it.watching }
        assertEquals(3L, loaded.scope?.entries)
        network.list(io.yamsergey.dta.present.network.LiveEvent.Selected("r1-1:2"))
        daemon.ops.listed = { emptyList() }
        daemon.ops.listScope = daemon.ops.listScope!!.copy(entries = 0, run = daemon.ops.listScope!!.run!!.copy(entries = 0))
        daemon.connect(ClientKind.CLI).client.call("network.clear", kotlinx.serialization.json.JsonObject(mapOf(
            "device" to JsonPrimitive("emulator-5554"), "app" to JsonPrimitive("com.example.shop"),
        )))
        val cleared = await { it.list.rows.isEmpty() && it.scope?.entries == 0L }
        assertEquals("r1-1:2", cleared.list.selectedId)
        assertTrue(cleared.list.selectedGone, "no longer in the list")
        assertEquals(0L, cleared.scope!!.run!!.entries)
        assertEquals(null, cleared.error)
        assertTrue(cleared.watching)
        // The tab's own Clear History does the same.
        daemon.ops.listScope = daemon.ops.listScope!!.copy(entries = 5)
        network.clear()
        await { it.scope?.entries == 5L && it.list.selectedGone }
    }

    /** D-053 (071 FR-004): with the Archive switch on, the export has the list's scope, as `dta network export --archive`. */
    @Test
    fun `export follows the Archive switch, off the current run, on everything kept (D-053)`() = runBlocking<Unit> {
        network.uiContext = kotlinx.coroutines.Dispatchers.Unconfined
        session.start()
        await { it.list.rows.size == 3 && it.watching }
        val out = java.io.File.createTempFile("d053", ".har").apply { deleteOnExit() }
        suspend fun exported(): io.yamsergey.dta.protocol.network.NetworkQuery {
            val before = daemon.ops.queries.size
            val done = kotlinx.coroutines.CompletableDeferred<Result<kotlinx.serialization.json.JsonObject>>()
            network.export(out.path) { done.complete(it) }
            withTimeout(5_000) { done.await() }.getOrThrow()
            return daemon.ops.queries.drop(before).first().second
        }
        assertEquals(false, exported().archive, "off: the app's current run")
        network.chooseSource(io.yamsergey.dta.present.network.ArchiveSessions.EVERYTHING)
        await { it.archiveOn && it.list.rows.size == 3 }
        assertEquals(true, exported().archive, "on: everything this computer keeps, as the list")
    }

    /** D-106: the source list's "All" is the archive switch on (this computer's whole history); Live puts it off. */
    @Test
    fun `choosing All in the source list gives the archive scope, Live takes it back (D-106)`() = runBlocking<Unit> {
        network.uiContext = kotlinx.coroutines.Dispatchers.Unconfined
        session.start()
        await { it.list.rows.size == 3 && it.watching }
        assertEquals(null, network.sourceChoice())
        network.chooseSource(io.yamsergey.dta.present.network.ArchiveSessions.EVERYTHING)
        await { it.archiveOn && it.archive == null }
        assertEquals(io.yamsergey.dta.present.network.ArchiveSessions.EVERYTHING, network.sourceChoice())
        network.chooseSource(null)
        await { !it.archiveOn && it.archive == null }
        assertEquals(null, network.sourceChoice())
        network.chooseSource("e1")
        await { it.archive == "e1" }
        assertEquals("e1", network.sourceChoice())
        network.chooseSource(io.yamsergey.dta.present.network.ArchiveSessions.EVERYTHING)
        await { it.archiveOn && it.archive == null }
    }

    /** 072 FR-013: the plugin's export is masked by default; "Export HAR with Secrets…" asks `unredacted`. */
    @Test
    fun `export is masked unless it is asked with secrets, and there is no Redact switch state`() = runBlocking<Unit> {
        network.uiContext = kotlinx.coroutines.Dispatchers.Unconfined
        session.start()
        await { it.list.rows.size == 3 && it.watching }
        val out = java.io.File.createTempFile("r072", ".har").apply { deleteOnExit() }
        suspend fun exported(unredacted: Boolean): io.yamsergey.dta.protocol.network.NetworkQuery {
            val before = daemon.ops.queries.size
            val done = kotlinx.coroutines.CompletableDeferred<Result<kotlinx.serialization.json.JsonObject>>()
            network.export(out.path, unredacted) { done.complete(it) }
            withTimeout(5_000) { done.await() }.getOrThrow()
            return daemon.ops.queries.drop(before).first().second
        }
        assertEquals(true, exported(false).redact, "masked by default")
        assertEquals(false, exported(true).redact, "with secrets only when asked")
        assertTrue(NetworkViewState::class.java.declaredFields.none { it.name == "redact" }, "no Redact state in the view")
    }

    @Test
    fun `clear empties the app's history and the list`() = runBlocking<Unit> {
        session.start()
        await { it.list.rows.size == 3 }
        network.clear()
        withTimeout(5_000) { while (daemon.ops.cleared == 0) kotlinx.coroutines.delay(20) }
        assertTrue(daemon.ops.cleared == 1)
    }

    @Test
    fun `switching the app drops the old list and its watch, an app without DTA loads nothing`() = runBlocking<Unit> {
        session.start()
        await { it.list.rows.size == 3 && it.watching }
        context.chooseApp("com.example.other")
        val other = await { it.app == "com.example.other" && !it.watching }
        assertEquals(0, other.list.rows.size)
        withTimeout(5_000) { context.state.first { it.connection == io.yamsergey.dta.present.context.Connection.NO_DTA } }
        val before = daemon.ops.queries.size
        context.chooseApp("com.example.shop")
        await { it.app == "com.example.shop" && it.list.rows.size == 3 && it.watching }
        assertTrue(daemon.ops.queries.size > before)
    }

    private fun waiting(catchingUp: Long?, reading: Boolean = false) {
        daemon.ops.history = daemon.ops.history.copy(device = daemon.ops.history.device!!.copy(catchingUp = catchingUp, reading = reading))
    }

    @Test
    fun `a wait that lasts is one background task with the app and how far it is, and it ends when caught up (068)`() = runBlocking<Unit> {
        network.waitPollMs = 20
        network.waitShowAfterMs = 150
        waiting(48_000)
        session.start()
        await { it.list.rows.size == 3 }
        val shown = await { it.wait != null }
        assertTrue(shown.wait!!.text.startsWith("DTA: catching up "), shown.wait!!.text)
        assertEquals(0.0, shown.wait!!.fraction!!, 0.001)
        waiting(12_000)
        await { s -> s.wait?.fraction?.let { kotlin.math.abs(it - 0.75) < 0.001 } == true }
        waiting(null, reading = true)
        val reading = await { it.wait?.text?.startsWith("DTA: reading the history of ") == true }
        assertEquals(null, reading.wait!!.fraction, "how far the app is in its history is not known")
        waiting(null)
        await { it.wait == null }
    }

    @Test
    fun `a short wait shows nothing (068)`() = runBlocking<Unit> {
        network.waitPollMs = 20
        network.waitShowAfterMs = 400
        waiting(300)
        session.start()
        await { it.list.rows.size == 3 }
        kotlinx.coroutines.delay(150)
        waiting(null)
        kotlinx.coroutines.delay(600)
        assertEquals(null, network.state.value.wait)
    }
}
