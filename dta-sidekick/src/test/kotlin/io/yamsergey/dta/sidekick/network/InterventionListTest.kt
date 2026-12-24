package io.yamsergey.dta.sidekick.network

import io.yamsergey.dta.protocol.network.ChangedField
import io.yamsergey.dta.protocol.network.Header
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.NetworkFilter
import io.yamsergey.dta.protocol.network.NetworkFilterEval
import io.yamsergey.dta.protocol.network.QueryLine
import io.yamsergey.dta.protocol.network.ScriptHandler
import io.yamsergey.dta.protocol.network.ScriptOrigin
import io.yamsergey.dta.sidekick.network.script.InterventionDiff
import io.yamsergey.dta.sidekick.network.script.ScriptRequest
import io.yamsergey.dta.sidekick.network.script.ScriptRuntime
import io.yamsergey.dta.sidekick.network.store.NetworkStore
import io.yamsergey.dta.sidekick.network.store.StorageDir
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Spec 081 T006: an entry changed by two scripts carries two records, each naming its script. */
class InterventionListTest {

    @TempDir
    lateinit var dir: File

    private val store by lazy { NetworkStore(StorageDir(dir), pid = 7) }
    private val recorder by lazy { NetworkRecorder(store) { _, _ -> } }
    private val scripts = ScriptRuntime()

    @AfterEach
    fun close() = store.close()

    @Test
    fun `an entry changed by two scripts carries two records in list order, each with its script's name and origin`() {
        val user = scripts.install(
            """function onRequest(req) { req.headers["X-User"] = "1"; description("tagged"); return req; }""", name = "tagger", origin = ScriptOrigin.USER,
        ).id
        val rule = scripts.install(
            """function onRequest(req) { sleep(5); description("delay 5 ms (rule)"); }""", name = "Delay 5 ms · /a", origin = ScriptOrigin.RULE,
        ).id

        val id = recorder.httpStarted("okhttp3", "GET", "http://h/a", emptyList(), null)
        val result = scripts.current()!!.onRequest(ScriptRequest("http://h/a", "GET", listOf(Header("A", "b")), "okhttp3", null, null))
        recorder.recordIntervention(id, InterventionDiff.records(ScriptHandler.REQUEST, result))
        scripts.account(ScriptHandler.REQUEST, result, id)

        val entry = store.get(id) as HttpEntry
        assertEquals(listOf(user, rule), entry.interventions.map { it.scriptId })
        assertEquals(listOf("tagger", "Delay 5 ms · /a"), entry.interventions.map { it.scriptName })
        assertEquals(listOf(false, true), entry.interventions.map { it.rule })
        assertEquals(listOf(ChangedField.HEADERS), entry.interventions[0].changed)
        assertEquals("tagged", entry.interventions[0].description)
        assertTrue((entry.interventions[1].delayMs ?: 0) >= 5)
        assertEquals("delay 5 ms (rule)", entry.interventions[1].description)

        // The query line: any listed script matches by id, script:rules matches the rule.
        fun hit(filter: NetworkFilter) = NetworkFilterEval(filter, entry.runId, { null }, bodyBytes = { _, _ -> null }).matches(entry) != null
        assertEquals(true, hit(NetworkFilter(scriptId = user)))
        assertEquals(true, hit(NetworkFilter(scriptId = rule)))
        assertEquals(true, hit(QueryLine.parse("script:rules").filter))
        assertEquals(false, hit(QueryLine.parse("script:nope").filter))
    }

    @Test
    fun `a second run of records for the same script merges into one`() {
        scripts.install("""function onRequest(req) { sleep(1); } function onResponse(res, req) { sleep(1); }""", name = "both")
        val id = recorder.httpStarted("okhttp3", "GET", "http://h/a", emptyList(), null)
        val request = ScriptRequest("http://h/a", "GET", emptyList(), "okhttp3", null, null)
        val first = scripts.current()!!.onRequest(request)
        val second = scripts.current()!!.onResponse(io.yamsergey.dta.sidekick.network.script.ScriptResponse(200, emptyList(), null), request)
        recorder.recordIntervention(id, InterventionDiff.records(ScriptHandler.REQUEST, first))
        recorder.recordIntervention(id, InterventionDiff.records(ScriptHandler.RESPONSE, second))
        val entry = store.get(id) as HttpEntry
        assertEquals(listOf(listOf(ScriptHandler.REQUEST, ScriptHandler.RESPONSE)), entry.interventions.map { it.handlers })
    }

    @Test
    fun `an untouched entry has no records`() {
        val id = recorder.httpStarted("okhttp3", "GET", "http://h/a", emptyList(), null)
        recorder.recordIntervention(id, emptyList())
        assertEquals(emptyList(), (store.get(id) as HttpEntry).interventions)
    }
}
