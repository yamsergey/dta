package io.yamsergey.dta.daemon.server

import io.yamsergey.dta.daemon.AgentSettings
import io.yamsergey.dta.protocol.network.Redactor
import io.yamsergey.dta.protocol.ops.ClientKind
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 077 F1 (FR-027, R10, SC-008): the app's values reach an agent masked, in every operation that shows them and in their
 * files; names, keys, types and ids stay; the `ide` connection reads them as they are; writes by id still work.
 */
class AppValuesMaskingTest {
    private val seeds = listOf(
        "SEED-VM-3d6a90", "SEED-SAVED-5b2c07", "SEED-NAV-ARG-9e1a55", "SEED-EXTRA-2c8d41", "SEED-FRAG-ARG-7f3b19",
        "SEED-PREF-4b7e21", "SEED-DB-8d2f63", "SEED-FILE-1a9c74", "SEED-PROTO-6e5d82", "SEED-HEAP-0a1b2c",
    )
    private val textFile = "token=SEED-FILE-1a9c74\n".toByteArray()
    private val binFile = ByteArray(64) { it.toByte() }.also { "SEED-BIN-0d4e19".toByteArray().copyInto(it, 16) }

    private fun json(s: String): JsonElement = Json.parseToJsonElement(s)

    private val fake = FakeOperations()
    private val sidekick = FakeSidekick { method, p ->
        when (method) {
            "runtime_viewmodels" -> json(
                """{"viewModels":[{"id":"v19","className":"app.SessionViewModel","key":"vm-19","owner":"activity Main","properties":[
                    {"path":"token","name":"token","kind":"stateflow","type":"String","value":"SEED-VM-3d6a90","short":"SEED-VM-3d6a90","hasValues":true,"editable":true},
                    {"path":"cart","name":"cart","kind":"field","type":"Cart","value":{"items":[{"name":"SEED-VM-3d6a90"}],"n":2},"short":"Cart{n=2}","hasValues":true,"part":"v19/cart","editable":false},
                    {"path":"items","name":"items","kind":"field","type":"ArrayList","short":"List<Item> (12)","part":"v19/items","editable":false}],
                  "savedState":[{"path":"session_token","name":"session_token","kind":"savedstate","type":"String","value":"SEED-SAVED-5b2c07","short":"SEED-SAVED-5b2c07","hasValues":true,"editable":true}]}]}""",
            )
            "runtime_viewmodel" -> json(
                """{"part":"v19","name":"SessionViewModel","type":"SessionViewModel","kind":"viewmodel","short":"SessionViewModel (2 properties)","className":"app.SessionViewModel","key":"vm-19",
                  "value":{"token":"SEED-VM-3d6a90"},"children":[
                    {"path":"token","name":"token","kind":"stateflow","type":"String","short":"SEED-VM-3d6a90","hasValues":true,"editable":true},
                    {"path":"savedState","name":"savedState","kind":"savedstate","type":"SavedStateHandle","short":"SavedStateHandle (1)","part":"v19/savedState","editable":false}]}""",
            )
            "runtime_navigation" -> json(
                """{"hosts":[{"id":"c1","kind":"navigation","backStack":[{"route":"account/{token}","arguments":{"token":"SEED-NAV-ARG-9e1a55"}}]},
                  {"id":"s1","kind":"navigation3","backStack":[{"route":"Account(token=SEED-NAV-ARG-9e1a55)","key":{"token":"SEED-NAV-ARG-9e1a55"}}]}]}""",
            )
            "runtime_activities" -> json(
                """{"pid":1,"process":"app","activities":[{"id":"a1","className":"app.Main","state":"resumed","task":1,"intent":"android.intent.action.VIEW app://open?t=SEED-EXTRA-2c8d41 .Main",
                  "intentExtras":{"seed_extra":"SEED-EXTRA-2c8d41"},"fragments":[{"className":"app.Frag","state":"resumed","arguments":{"seed_arg":"SEED-FRAG-ARG-7f3b19"}}]}]}""",
            )
            "runtime_heap_fields" -> json(
                """{"fields":{"instance":4294967297,"className":"app.Session","fields":[{"name":"token","declaredIn":"app.Session","type":"java.lang.String","value":"SEED-HEAP-0a1b2c","length":16},
                  {"name":"next","declaredIn":"app.Session","type":"app.Next","ref":4294967298,"class":"app.Next"}]}}""",
            )
            "data_prefs_read" -> json("""{"store":"prefs:agent_seeds","entries":[{"key":"api_token","type":"string","value":"SEED-PREF-4b7e21"}],"access":"live","accessNote":"n"}""")
            "data_db_query" -> json("""{"store":"db:seeds.db","columns":["id","token"],"rows":[[{"type":"integer","value":"1"},{"type":"text","value":"SEED-DB-8d2f63"}]],"offset":0,"total":1}""")
            "data_files_read" -> {
                val bytes = if (p["path"]!!.jsonPrimitive.content.endsWith(".bin")) binFile else textFile
                buildJsonObject { put("path", p["path"]!!.jsonPrimitive.content); put("offset", 0); put("base64", Base64.getEncoder().encodeToString(bytes)); put("sizeBytes", bytes.size.toLong()) }
            }
            "data_proto_read" -> {
                val raw = byteArrayOf(0x0a, 0x11) + "SEED-PROTO-6e5d82".toByteArray()
                buildJsonObject { put("store", "datastore:seed_profile.pb"); put("base64", Base64.getEncoder().encodeToString(raw)); put("sizeBytes", raw.size); put("access", "file"); put("accessNote", "n") }
            }
            "runtime_vm_set" -> json("""{"store":"viewmodel v11","change":"CounterViewModel.count = ${p["value"]!!.jsonPrimitive.content}","access":"live"}""")
            else -> error(method)
        }
    }.also { fake.sidekick = it }

    private val agents = AgentSettings.inMemory(true)
    private val dispatcher = OperationDispatcher(fake, Selector(fake::devices, fake::apps), agents = agents)
    private val dir = Files.createTempDirectory("masking").toFile()

    private fun call(op: String, kind: ClientKind?, vararg params: Pair<String, Any>): JsonObject = runBlocking {
        dispatcher.dispatch(op, buildJsonObject { params.forEach { (k, v) -> when (v) { is Boolean -> put(k, v); is Number -> put(k, v); else -> put(k, v.toString()) } } }, kind).result.jsonObject
    }

    /** Every FR-027 operation, as asked in the sweep; the ones with `output` write to [dir]. */
    private fun sweep(kind: ClientKind?): Map<String, JsonObject> = mapOf(
        "runtime.viewmodels" to call("runtime.viewmodels", kind),
        "runtime.viewmodels detailed" to call("runtime.viewmodels", kind, "form" to "detailed"),
        "runtime.viewmodels output" to call("runtime.viewmodels", kind, "output" to File(dir, "vms-$kind.jsonl").path),
        "runtime.viewmodel" to call("runtime.viewmodel", kind, "part" to "v19"),
        "runtime.navigation" to call("runtime.navigation", kind),
        "runtime.activities" to call("runtime.activities", kind),
        "runtime.heap.fields" to call("runtime.heap.fields", kind, "instance" to 4294967297L, "values" to true),
        "data.prefs.read" to call("data.prefs.read", kind, "store" to "prefs:agent_seeds"),
        "data.db.query" to call("data.db.query", kind, "store" to "db:seeds.db", "sql" to "SELECT * FROM accounts"),
        "data.db.query output" to call("data.db.query", kind, "store" to "db:seeds.db", "sql" to "SELECT * FROM accounts", "output" to File(dir, "db-$kind.jsonl").path),
        "data.files.read" to call("data.files.read", kind, "path" to "data:/files/seeds/seed.txt"),
        "data.files.read output" to call("data.files.read", kind, "path" to "data:/files/seeds/seed.txt", "output" to File(dir, "file-$kind.txt").path),
        "data.proto.read" to call("data.proto.read", kind, "store" to "datastore:seed_profile.pb"),
    )

    @Test
    fun `no seeded value reaches an agent in any answer or file, and every answer says it is masked`() {
        for (kind in listOf(ClientKind.MCP, ClientKind.MCP_HTTP, ClientKind.CLI, null)) {
            val misses = mutableListOf<String>()
            for ((what, answer) in sweep(kind)) {
                val text = answer.toString()
                seeds.filter { it in text }.forEach { misses += "$kind $what holds $it" }
                if (!text.contains("redact")) misses += "$kind $what does not say it is masked"
                if (answer["redaction"]?.jsonObject?.get("forAgents") == null) misses += "$kind $what has no redaction statement for agents"
            }
            dir.listFiles().orEmpty().filter { it.name.contains("-$kind.") }.forEach { f ->
                val t = f.readText()
                seeds.filter { it in t }.forEach { misses += "$kind file ${f.name} holds $it" }
            }
            assertEquals(3, dir.listFiles().orEmpty().count { it.name.contains("-$kind.") }, "$kind: the three output files")
            assertEquals(emptyList(), misses)
        }
    }

    @Test
    fun `a text file written to output answers its file target, masked or not (D-232)`() {
        for (kind in listOf(ClientKind.MCP, ClientKind.CLI, ClientKind.IDE)) {
            val target = File(dir, "target-$kind.txt")
            val answer = call("data.files.read", kind, "path" to "data:/files/seeds/seed.txt", "output" to target.path)
            val file = answer["file"]?.jsonObject
            assertTrue(file != null, "$kind: no file target in $answer")
            assertEquals(target.absolutePath, file!!["path"]!!.jsonPrimitive.content, kind.toString())
            assertEquals(target.length(), file["sizeBytes"]!!.jsonPrimitive.content.toLong(), kind.toString())
            assertEquals(64, file["sha256"]!!.jsonPrimitive.content.length, kind.toString())
            assertEquals(1, file["items"]!!.jsonPrimitive.content.toInt(), kind.toString())
        }
    }

    @Test
    fun `names, keys, types, ids and counts stay readable`() {
        val all = sweep(ClientKind.MCP).values.joinToString { it.toString() }
        for (word in listOf("session_token", "api_token", "seed_extra", "seed_arg", "v19/cart", "List<Item> (12)", "SessionViewModel", "account/{token}", "4294967298", "app.Next", "\"columns\"")) {
            assertTrue(word in all, "$word is readable: $all")
        }
        assertTrue(Regex("""\[redacted len=14 #[0-9a-f]{12}]""").containsMatchIn(all), "a masked value states its length and fingerprint")
    }

    @Test
    fun `the plugin's connection reads every value as it is`() {
        val all = sweep(ClientKind.IDE).values.joinToString { it.toString() }
        assertEquals(emptyList(), seeds.filter { it !in all && it != "SEED-BIN-0d4e19" }, "seeds the IDE does not see")
        assertTrue("redaction" !in all)
    }

    @Test
    fun `with the setting off an agent reads values and the answer says nothing was masked`() {
        agents.setRedaction(false)
        val a = call("runtime.viewmodels", ClientKind.MCP)
        assertTrue("SEED-VM-3d6a90" in a.toString())
        assertEquals("false", a["redaction"]!!.jsonObject["applied"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a binary file is refused for an agent with masking on, the plugin reads it`() {
        for (kind in listOf(ClientKind.MCP, ClientKind.CLI)) {
            val e = assertFailsWith<ClientException> { call("data.files.read", kind, "path" to "data:/files/seeds/seed.bin") }
            assertTrue("binary" in e.message!!.lowercase() && "masked" in e.message!!.lowercase(), e.message)
        }
        assertTrue(call("data.files.read", ClientKind.IDE, "path" to "data:/files/seeds/seed.bin").toString().contains("base64"))
    }

    @Test
    fun `a write by id takes the agent's value as it is`() {
        val r = call("runtime.vm.set", ClientKind.MCP, "viewModel" to "v11", "path" to "count", "value" to "7")
        assertEquals("7", sidekick.requests.last().second["value"]!!.jsonPrimitive.content)
        assertTrue("count = 7" in r.toString())
    }

    @Test
    fun `equal values share a fingerprint across operations`() {
        Redactor.use(null)
        val vms = call("runtime.viewmodels", ClientKind.MCP, "form" to "detailed").toString()
        val part = call("runtime.viewmodel", ClientKind.MCP, "part" to "v19").toString()
        val fp = Regex("""#([0-9a-f]{12})""")
        val a = fp.findAll(vms).map { it.groupValues[1] }.toSet()
        val b = fp.findAll(part).map { it.groupValues[1] }.toSet()
        assertTrue(a.intersect(b).isNotEmpty(), "the token masks alike in the listing and the part: $a vs $b")
    }
}
