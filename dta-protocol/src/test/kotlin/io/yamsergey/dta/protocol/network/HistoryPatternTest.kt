package io.yamsergey.dta.protocol.network

import io.yamsergey.dta.protocol.rpc.CapabilityStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Feature 053: body patterns through the history view (list hits, search, not-searched). */
class HistoryPatternTest {
    private fun body(part: BodyPart) = BodyInfo(part, storedBytes = 10, contentType = "application/json", completeness = Completeness.COMPLETE)
    private fun http(n: Int, response: String) =
        HttpEntry("r1:$n", "r1", n * 100L, "okhttp3", method = "GET", url = "https://api.example.test/v1/$n", state = HttpState.COMPLETE, status = 200, responseBody = body(BodyPart.RESPONSE)) to response

    private val data = listOf(
        http(1, """{"orderId": 7, "status": "ok"}"""),
        http(2, """{"orderId":123,"status":"failed"}"""),
        http(3, """{"note":"no order here"}"""),
        http(4, "a".repeat(200)),
    )
    private val entries = data.map { it.first }
    private val bodies = data.associate { it.first.id to it.second }

    private fun view() = NetworkHistoryView(
        { entries }, { id -> entries.firstOrNull { it.id == id } },
        { HistoryContext("r1", Coverage(searched = 0, stored = entries.size, persisted = true), CapabilityStatus("network", CapabilityStatus.Status.AVAILABLE)) },
        bodyBytes = { e, _ -> bodies[e.id]?.let { NetworkFilterEval.BodyBytes(it.toByteArray(), true) } },
    )

    @Test
    fun `list keeps matches and marks the matched span`() {
        val page = view().list(NetworkQuery(q = """resp:/"orderId":\s*\d+/"""))
        assertEquals(listOf("r1:2", "r1:1"), page.entries.map { it.id })
        val hit = page.hits!!.getValue("r1:2").single()
        assertEquals(SearchPlace.RESPONSE_BODY, hit.place)
        assertEquals(""""orderId":123""", bodies.getValue("r1:2").substring(hit.start, hit.end))
    }

    @Test
    fun `search takes a pattern instead of a word, and words with it`() {
        val v = view()
        val only = v.search(NetworkQuery(q = """body:/"status"\s*:\s*"(failed|rejected)"/"""))
        assertEquals(listOf("r1:2"), only.entries.map { it.id })
        assertEquals("/\"status\"\\s*:\\s*\"(failed|rejected)\"/", only.entries.single().hits.single().term)
        val both = v.search(NetworkQuery(q = "body:/orderid/ ok"))
        assertEquals(listOf("r1:1"), both.entries.map { it.id })
        assertEquals(setOf("/orderid/", "ok"), both.entries.single().hits.map { it.term }.toSet())
    }

    /**
     * D-314 review (041 FR-004): a body this computer holds no copy of is either not here yet or never going to be (the app no longer had it);
     * the statements say which, and only the first says "not copied from the app yet". The preview statement follows the same rule.
     */
    private fun bigView(gone: Boolean) = NetworkHistoryView(
        { listOf(big) }, { id -> listOf(big).firstOrNull { it.id == id } },
        { HistoryContext("r1", Coverage(searched = 0, stored = 1, persisted = true), CapabilityStatus("network", CapabilityStatus.Status.AVAILABLE)) },
        bodyBytes = { _, _ -> null }, bodyGone = { _, _ -> gone },
    )
    private val big = HttpEntry("r1:9", "r1", 900, "okhttp3", method = "GET", url = "https://api.example.test/big", state = HttpState.COMPLETE, status = 200,
        responseBody = BodyInfo(BodyPart.RESPONSE, 20_971_520, contentType = "application/octet-stream", binary = true, completeness = Completeness.COMPLETE))
    private val withPreview = HttpEntry("r1:8", "r1", 800, "okhttp3", method = "GET", url = "https://api.example.test/p", state = HttpState.COMPLETE, status = 200,
        responseBody = BodyInfo(BodyPart.RESPONSE, 5_000, contentType = "text/plain", preview = "the first characters of a longer text", completeness = Completeness.COMPLETE))

    @Test
    fun `a body filter says not copied yet only of a body that may still come`() {
        val yet = bigView(gone = false).list(NetworkQuery(q = "body:zzqq")).coverage.notSearched.orEmpty()
        assertTrue(yet.any { "not copied from the app yet" in it && "(1)" in it }, "$yet")
        val never = bigView(gone = true).list(NetworkQuery(q = "body:zzqq")).coverage.notSearched.orEmpty()
        assertTrue(never.none { "not copied from the app yet" in it || "yet" in it }, "a body that will not come is not said to be coming: $never")
        assertTrue(never.any { "holds no copy" in it && "(1)" in it }, "$never")
    }

    @Test
    fun `a search by preview says not copied yet only of a body that may still come`() {
        fun said(gone: Boolean) = NetworkHistoryView(
            { listOf(withPreview) }, { withPreview },
            { HistoryContext("r1", Coverage(searched = 0, stored = 1, persisted = true), CapabilityStatus("network", CapabilityStatus.Status.AVAILABLE)) },
            bodyBytes = { _, _ -> null }, bodyGone = { _, _ -> gone },
        ).search(NetworkQuery(q = "first")).coverage.notSearched.orEmpty()
        assertTrue(said(false).any { "first 256 characters" in it && "not copied from the app yet" in it }, "${said(false)}")
        assertTrue(said(true).none { "yet" in it }, "${said(true)}")
        assertTrue(said(true).any { "first 256 characters" in it && "holds no copy" in it }, "${said(true)}")
    }

    @Test
    fun `a body with no preview and no copy is counted by what it is, not as unreadable`() {
        val text = HttpEntry("r1:7", "r1", 700, "okhttp3", method = "GET", url = "https://api.example.test/t", state = HttpState.COMPLETE, status = 200,
            responseBody = BodyInfo(BodyPart.RESPONSE, 90_000, contentType = "text/plain", completeness = Completeness.COMPLETE))
        val said = NetworkHistoryView(
            { listOf(text) }, { text },
            { HistoryContext("r1", Coverage(searched = 0, stored = 1, persisted = true), CapabilityStatus("network", CapabilityStatus.Status.AVAILABLE)) },
            bodyBytes = { _, _ -> null },
        ).search(NetworkQuery(q = "first")).coverage.notSearched.orEmpty()
        assertTrue(said.none { "could not read" in it }, "$said")
        assertTrue(said.any { "not copied from the app yet" in it && "no preview" in it }, "$said")
    }
}
