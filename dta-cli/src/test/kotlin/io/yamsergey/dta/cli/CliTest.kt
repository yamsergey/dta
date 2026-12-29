package io.yamsergey.dta.cli

import io.yamsergey.dta.cli.format.Formatters
import io.yamsergey.dta.cli.format.Style
import io.yamsergey.dta.testing.TestDaemon
import io.yamsergey.dta.protocol.ops.Catalog
import io.yamsergey.dta.protocol.ops.DeviceInfo
import io.yamsergey.dta.protocol.ops.Selected
import io.yamsergey.dta.protocol.rpc.DtaJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CliTest {
    private val daemon = TestDaemon()
    private val outBytes = ByteArrayOutputStream()
    private val errBytes = ByteArrayOutputStream()
    private val out = PrintStream(outBytes, true)
    private val err = PrintStream(errBytes, true)
    private val stdout get() = outBytes.toString()
    private val stderr get() = errBytes.toString()

    private var awaitExit: (Long) -> Unit = {}
    private var existing: (suspend () -> io.yamsergey.dta.client.DaemonClient?)? = null

    @AfterTest
    fun close() = daemon.close()

    // --- saved filters (043)

    @Test
    fun `filter words starting with a dash are values, also -h`() {
        assertEquals(0, dta("network", "filters", "add", "-host:a.example.test", "status:2xx", "-url:/health"))
        assertEquals(listOf("-host:a.example.test", "status:2xx", "-url:/health"), daemon.ops.savedWords.toList())
        assertEquals(0, dta("network", "filters", "remove", "-url:/health"))
        assertEquals(listOf("-host:a.example.test", "status:2xx"), daemon.ops.savedWords.toList())
    }

    // --- streamed search and the archive switch (071)

    @Test
    fun `network search prints each row as it is found, then the run's scope and how to include the archive`() {
        val printed = java.util.concurrent.CopyOnWriteArrayList<String>()
        daemon.ops.findWalk = { _, _ ->
            { _, onItem ->
                onItem(io.yamsergey.dta.protocol.network.FoundItem(daemon.ops.entries[1]))
                // The first row is out before the walk ends.
                val deadline = System.currentTimeMillis() + 3_000
                while ("api.example.com/v1/cart" !in stdout && System.currentTimeMillis() < deadline) Thread.sleep(10)
                printed += stdout
                onItem(io.yamsergey.dta.protocol.network.FoundItem(daemon.ops.entries[0]))
                io.yamsergey.dta.protocol.network.FindEnd(null, null)
            }
        }
        assertEquals(0, dta("network", "search", "cart"), stderr)
        assertTrue("api.example.com/v1/cart" in printed.single(), "the first row was printed while it searched: ${printed.single()}")
        val lines = stdout.trim().lines()
        assertTrue(lines[0].contains("/v1/cart") && lines[1].contains("/v1/catalog"), stdout)
        assertEquals("2 shown · 3 in this run · earlier runs are in the archive (--archive includes them)", lines.last())
        assertEquals(false, daemon.ops.finds.single().archive)
    }

    @Test
    fun `network search --output writes the file target, not the stream (D-231)`() {
        val file = java.nio.file.Files.createTempDirectory("dta-cli-search").resolve("search.jsonl").toFile()
        assertEquals(0, dta("--json", "network", "search", "cart", "--output", file.path), stderr)
        assertTrue(file.isFile, "the file is written: $stdout")
        val result = kotlinx.serialization.json.Json.parseToJsonElement(stdout.trim()).let { it as kotlinx.serialization.json.JsonObject }["result"] as kotlinx.serialization.json.JsonObject
        val target = result["file"] as? kotlinx.serialization.json.JsonObject
        assertTrue(target != null, "a file target: $stdout")
        assertEquals(file.path, (target!!["path"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertTrue(daemon.ops.finds.isEmpty(), "no stream was started")
    }

    @Test
    fun `--archive includes the whole history, and --json prints the search page once with its state`() {
        assertEquals(0, dta("--json", "network", "search", "cart", "--archive"), stderr)
        assertEquals(true, daemon.ops.finds.single().archive)
        val doc = kotlinx.serialization.json.Json.parseToJsonElement(stdout.trim()).let { it as kotlinx.serialization.json.JsonObject }
        val result = doc["result"] as kotlinx.serialization.json.JsonObject
        assertEquals("done", (result["state"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals(1, stdout.trim().lines().size)
    }

    @Test
    fun `network list takes --archive and names its scope`() {
        assertEquals(0, dta("network", "list", "--archive"), stderr)
        assertEquals(true, daemon.ops.queries.last().second.archive)
        assertEquals(0, dta("network", "list", "--archive-scope", "all"), stderr)
        assertEquals(io.yamsergey.dta.protocol.network.ArchiveScope(all = true), daemon.ops.queries.last().second.archiveScope)
    }

    @Test
    fun `--typos asks for the one-typo allowance - without it search words are exact (decision 2026-11-22)`() {
        assertEquals(0, dta("network", "search", "tokan"), stderr)
        assertEquals(false, daemon.ops.finds.last().typos)
        assertEquals(listOf(io.yamsergey.dta.protocol.network.Term("tokan")), daemon.ops.finds.last().resolved().second)
        assertEquals(0, dta("network", "search", "tokan", "--typos"), stderr)
        assertEquals(listOf(io.yamsergey.dta.protocol.network.Term("tokan", typos = true)), daemon.ops.finds.last().resolved().second)
        assertEquals(0, dta("network", "list", "-q", "tokan", "--typos"), stderr)
        assertEquals(true, daemon.ops.queries.last().second.typos)
        assertTrue(io.yamsergey.dta.protocol.ops.Catalog.agentTools.single { it.name == "network.search" }.params.any { it.name == "typos" }, "MCP network_search takes typos")
    }

    // --- daemon status / stop (T045)

    @Test
    fun `stop with no daemon says so and starts nothing`() {
        existing = { null }
        assertEquals(0, dta("daemon", "stop"))
        assertEquals("No DTA daemon is running.", stdout.trim())
    }

    /** CLIENT-088: what the daemon takes down with it (its forwards) is gone when the command returns. */
    @Test
    fun `stop returns once the daemon's process has ended`() {
        var pid = 0L
        var waitedFor: Long? = null
        existing = { daemon.connect().client.also { pid = it.daemon.pid } }
        awaitExit = { waitedFor = it; assertEquals("", stdout, "said before the daemon ended") }
        assertEquals(0, dta("daemon", "stop"))
        assertEquals(pid, waitedFor)
    }

    @Test
    fun `stop reaches the running daemon whatever its version`() {
        existing = { daemon.connect().client }
        assertEquals(0, dta("daemon", "stop"))
        assertTrue("is stopping" in stdout, stdout)
    }

    /** A search that fails prints no result of its own, and says and exits as `network list` does for the same reason. */
    @Test
    fun `a search of an app that is not running fails as a list does, with no Not found first`() {
        daemon.ops.findWalk = { _, _ -> { _, _ -> throw io.yamsergey.dta.daemon.adb.AppNotRunningException("io.example is not running on emulator-5554 — launch it first") } }
        val code = dta("network", "search", "token")
        assertTrue("Not found" !in stdout && "Search failed" !in stdout, stdout)
        assertTrue("io.example is not running on emulator-5554 — launch it first; DTA works only in apps built with DTA inside." in stderr, stderr)
        assertEquals(ExitCodes.NOT_AVAILABLE, code)
    }

    /** D-446: an app whose history this computer holds was built with DTA: that is not offered as the cause. */
    @Test
    fun `a history not read does not suggest the app is built without DTA`() {
        daemon.ops.findWalk = { _, _ -> { _, _ -> throw io.yamsergey.dta.daemon.adb.HistoryUnreadException("io.example is not running on emulator-5554 — launch it first; the history it recorded on the device was not read") } }
        val code = dta("network", "search", "token")
        assertTrue("was not read" in stderr && "built with DTA" !in stderr, stderr)
        assertEquals(ExitCodes.NOT_AVAILABLE, code)
    }

    /** D-451: a search made while this computer is still reading the device says the answer is not complete, as a list does. */
    @Test
    fun `a search behind the device says so in the words of a list`() {
        fun page(found: Boolean) = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"state":"done","scope":{"archive":false,"entries":491,"hostLagRecords":290039}}""",
        ) as kotlinx.serialization.json.JsonObject
        val text = Formatters(Style.PLAIN).findEnd(page(true), shown = 2)
        assertTrue("290039 records not read from the device yet" in text, text)
        val none = Formatters(Style.PLAIN).findEnd(page(false), shown = 0)
        assertTrue("Nothing to show yet: 290039 records not read from the device yet. Ask again shortly." in none, none)
        assertTrue("Not found" !in none, none)
        assertEquals(1, Regex("290039").findAll(none).count(), none)
    }

    private fun dta(vararg args: String, cwd: File = File("/work")): Int {
        val runner = Runner(connect = { daemon.connect() }, existing = { existing?.invoke() }, awaitExit = { awaitExit(it) }, out = out, err = err, formatters = { Formatters(Style.PLAIN) })
        return Cli(runner = runner::run, mcp = { 0 }, out = out, err = err, cwd = cwd).run(arrayOf(*args))
    }

    // --- Timeline and state (features 015/016)

    private val click = io.yamsergey.dta.protocol.timeline.TimelineEvent(
        "1:1", 1, 1, 1_793_000_000_001, "input", "input/click",
        input = io.yamsergey.dta.protocol.timeline.InputPayload(io.yamsergey.dta.protocol.timeline.InputAction.CLICK, text = "Delete", via = "view"),
    )
    private val toast = io.yamsergey.dta.protocol.timeline.TimelineEvent(
        "1:2", 2, 2, 1_793_000_000_002, "ui", "ui/toast",
        ui = io.yamsergey.dta.protocol.ui.UiEvent("1:2", 2, 2, 1_793_000_000_002, io.yamsergey.dta.protocol.ui.UiEventKind.TOAST, io.yamsergey.dta.protocol.ui.UiSource.TOAST, text = "Saved", durationMs = 2_000),
        causes = listOf(io.yamsergey.dta.protocol.timeline.CauseLink("1:1", io.yamsergey.dta.protocol.timeline.Basis.EXACT, "issued-during:click")),
        facets = listOf(io.yamsergey.dta.protocol.timeline.FacetChange("app.cart", "empty", "items")),
    )

    @Test
    fun `timeline events lists every source one line per event with causes and the next cursor`() {
        daemon.ops.timeline.ingest(io.yamsergey.dta.protocol.timeline.TimelineRead(1, listOf(click, toast), lastSeq = 2))
        assertEquals(0, dta("timeline", "events"), stderr)
        val lines = stdout.trim().lines()
        assertTrue(lines[0].endsWith("input    click \"Delete\""), stdout)
        assertTrue(lines[1].endsWith("ui       toast  \"Saved\" (short)  · app.cart items → empty  ← click \"Delete\" (exact)"), stdout)
        assertEquals("next: t1:2", lines.last())
    }

    @Test
    fun `timeline sequence prints what is here and a line per row`() {
        daemon.ops.sequence = io.yamsergey.dta.protocol.timeline.SequencePage(
            listOf(
                io.yamsergey.dta.protocol.timeline.SequenceStep(1_000, "user", "app", "tap \"Go\""),
                io.yamsergey.dta.protocol.timeline.SequenceStep(1_001, "app", label = "→ Home", linked = true),
            ),
            2, listOf(io.yamsergey.dta.protocol.timeline.SequenceLane("user", "You"), io.yamsergey.dta.protocol.timeline.SequenceLane("app", "App")), startWallMs = 1_000,
        )
        assertEquals(0, dta("timeline", "sequence", "-q", "status:5xx"), stderr)
        assertTrue("2 rows" in stdout, stdout)
        assertTrue("You → App  tap \"Go\"" in stdout, stdout)
        assertTrue("App  ⤷ Home" in stdout, stdout)
    }

    @Test
    fun `timeline causes prints the chain and state prints the facets`() {
        daemon.ops.timeline.ingest(io.yamsergey.dta.protocol.timeline.TimelineRead(1, listOf(click, toast), lastSeq = 2))
        assertEquals(0, dta("timeline", "causes", "1:2"), stderr)
        assertTrue(stdout.lines()[1].startsWith("  ← exact issued-during:click  1:1  input"), stdout)
        assertEquals(0, dta("state"), stderr)
        assertTrue("app.cart = empty" in stdout, stdout)
        assertEquals(0, dta("state", "graph", "--facets", "app.cart"), stderr)
        assertTrue("items → empty" in stdout, stdout)
    }

    // --- Command tree (T025)

    @Test
    fun `one leaf per catalog operation, plus the host-local mcp and run`() {
        val cli = Cli(runner = { _, _, _ -> 0 }, mcp = { 0 })
        assertEquals((Catalog.all.map { it.cliPath } + listOf(listOf("mcp"), listOf("run"))).toSet(), cli.leafPaths().toSet())
        assertTrue(listOf("--url", "--status", "--kinds", "--since-ms") .all { it in cli.parameterNames(listOf("network", "list")) })
        assertTrue("--redact" !in cli.parameterNames(listOf("network", "list")) && "--allow-unredacted" !in cli.parameterNames(listOf("network", "body")), "no per-call redaction (072)")
        assertTrue(listOf("--url").all { it in cli.parameterNames(listOf("network", "list")) })
        assertTrue("ID" in cli.parameterNames(listOf("network", "entry")))
    }

    // --- JSON output (T028)

    @Test
    fun `json prints exactly the selected document`() {
        assertEquals(0, dta("--json", "network", "list"))
        val selected = DtaJson.decodeFromString(Selected.serializer(), stdout.trim())
        assertEquals("emulator-5554", selected.selection!!.device)
        assertEquals(3, selected.result.jsonObject["entries"]!!.jsonArray.size)
        assertEquals("", stderr, "no selection chatter in json mode")
    }

    @Test
    fun `human mode states the automatic selection on stderr`() {
        assertEquals(0, dta("network", "list"))
        assertTrue("device emulator-5554 (only device) · app com.example.shop (foreground)" in stderr, stderr)
        assertTrue("POST" in stdout && "503" in stdout && "* scripted" in stdout && ".. pending" in stdout, stdout)
        assertTrue(Regex("3 shown · \\d+ in this run · earlier runs are in the archive \\(--archive includes them\\)").containsMatchIn(stdout), stdout)
    }

    @Test
    fun `named device and app are not restated`() {
        assertEquals(0, dta("-d", "emulator-5554", "-a", "com.example.shop", "network", "clear"))
        assertEquals("", stderr)
        assertEquals("Cleared 3 entries.", stdout.trim())
    }

    @Test
    fun `paths are made absolute against the working directory`() {
        val dir = kotlin.io.path.createTempDirectory("dta-cwd").toFile()
        File(dir, "s.js").writeText("// script")
        assertEquals(0, dta("network", "script", "set", "s.js", cwd = dir))
        assertTrue("Network script abc1 \"s.js\" (user) on" in stdout, stdout)
    }

    @Test
    fun `an empty path stays empty so the daemon picks the answers folder`() {
        assertEquals("", absolutePath(File("/work"), ""))
        assertEquals("/work/a.jsonl", absolutePath(File("/work"), "a.jsonl"))
        assertEquals("/x/a.jsonl", absolutePath(File("/work"), "/x/a.jsonl"))
    }

    // --- Layout with the screen (feature 014, T008)

    @Test
    fun `layout --screen saves the image to a file and says how it lines up`() {
        daemon.ops.screenCapture = daemon.ops.capture.copy(
            screenImage = io.yamsergey.dta.protocol.layout.ScreenImage(
                state = io.yamsergey.dta.protocol.layout.ScreenImageState.PRESENT, widthPx = 1080, heightPx = 2400,
                alignment = io.yamsergey.dta.protocol.layout.Alignment(io.yamsergey.dta.protocol.layout.AlignmentKind.ALIGNED),
                file = io.yamsergey.dta.protocol.answers.FileTarget("/work/shot.png", 36_167, "ab"),
            ),
            degraded = listOf(io.yamsergey.dta.protocol.rpc.DegradationMarker("layout", "screen-changed-during-capture: Toast appeared")),
        )
        assertEquals(0, dta("layout", "--screen", "shot.png"))
        assertEquals(io.yamsergey.dta.daemon.layout.ScreenRequest("/work/shot.png"), daemon.ops.screenRequests.last())
        assertTrue("Screen: /work/shot.png — 1080×2400, aligned" in stdout, stdout)
        assertTrue("screen-changed-during-capture: Toast appeared" in stdout, stdout)
    }

    @Test
    fun `layout --screen needs a file, and the inline image is never offered on the command line`() {
        assertEquals(ExitCodes.USAGE, dta("layout", "--screen"))
        val names = Cli(runner = { _, _, _ -> 0 }, mcp = { 0 }).parameterNames(listOf("layout"))
        assertTrue("--screen" in names, "$names")
        assertFalse("--screen-output" in names, "$names")
    }

    @Test
    fun `an image that was not taken is said so`() {
        daemon.ops.screenCapture = daemon.ops.capture.copy(
            screenImage = io.yamsergey.dta.protocol.layout.ScreenImage(
                state = io.yamsergey.dta.protocol.layout.ScreenImageState.BLOCKED, reason = "pkg/.Main is a secure window",
            ),
        )
        assertEquals(0, dta("layout", "--screen", "shot.png"))
        assertTrue("Screen: not saved — blocked: pkg/.Main is a secure window" in stdout, stdout)
    }

    // --- Exit codes (T027)

    @Test
    fun `usage errors exit 2`() {
        assertEquals(ExitCodes.USAGE, dta("network", "list", "--kinds", "carrier-pigeon"))
        assertEquals(ExitCodes.USAGE, dta("network", "entry"))
        assertEquals(ExitCodes.USAGE, dta("network", "list", "--status", "teapot"))
    }

    @Test
    fun `not found and not available exit 3 with the reason`() {
        assertEquals(ExitCodes.NOT_AVAILABLE, dta("network", "mapping", "remove", "nope"))
        assertTrue("No mapping 'nope'" in stderr, stderr)
        daemon.ops.deviceList = listOf(DeviceInfo("a", "online"), DeviceInfo("b", "online"))
        assertEquals(ExitCodes.NOT_AVAILABLE, dta("network", "list"))
        assertTrue("Several devices" in stderr && "a, b" in stderr, stderr)
    }

    // --- Formatters (T026)

    @Test
    fun `layout and status read like the design system`() {
        assertEquals(0, dta("layout"))
        assertTrue("view FrameLayout android:id/content #1" in stdout, stdout)
        assertTrue("    view Button #2 \"Pay\"" in stdout, stdout)
        outBytes.reset()
        assertEquals(0, dta("daemon", "status"))
        assertTrue("DTA daemon 0.1.0 (build 2026-10-28T10:00:00Z)  pid 42  up 1m 5s" in stdout, stdout)
        assertTrue("clients 1" in stdout && "adb /sdk/adb" in stdout, stdout)
    }

    @Test
    fun `colour uses the 16-colour mapping only when asked`() {
        val plain = Formatters(Style.PLAIN).format("network.clear", JsonObject(mapOf("clearedEntries" to kotlinx.serialization.json.JsonPrimitive(1))))
        assertFalse('\u001b' in plain)
        val coloured = Style(color = true, unicode = true).mark(io.yamsergey.dta.present.StatementKind.SCRIPTED, "scripted")
        assertEquals("\u001b[95m✎ scripted\u001b[0m", coloured)
    }

    @Test
    fun `version`() {
        assertEquals(0, dta("--version"))
        assertTrue(stdout.startsWith("dta "), stdout)
    }

    // --- apps watch (feature 009, T015)

    @Test
    fun `apps still lists the apps, apps watch follows their connections`() {
        assertEquals(0, dta("apps"))
        assertTrue("com.example.shop" in stdout, stdout)
        outBytes.reset()

        val exit = java.util.concurrent.atomic.AtomicInteger(-1)
        val watch = kotlin.concurrent.thread { exit.set(dta("-d", "emulator-5554", "apps", "watch")) }
        waitFor { "Watching app connections" in stderr }
        daemon.ops.appEventFlow.tryEmit(io.yamsergey.dta.protocol.ops.AppConnectionEvent("emulator-5554", "com.example.shop", "connected"))
        daemon.ops.appEventFlow.tryEmit(io.yamsergey.dta.protocol.ops.AppConnectionEvent("emulator-5554", "com.example.shop", "lost", "the app's sidekick stopped answering"))
        waitFor { "lost" in stdout }
        daemon.close()
        watch.join(5_000)

        val lines = stdout.lines().filter { it.isNotBlank() }
        assertTrue(lines[0].endsWith("emulator-5554  com.example.shop  running (foreground)"), lines[0])
        assertTrue(lines[1].endsWith("emulator-5554  com.example.shop  connected"), lines[1])
        assertTrue(lines[2].endsWith("emulator-5554  com.example.shop  lost: the app's sidekick stopped answering"), lines[2])
        assertEquals(ExitCodes.NOT_AVAILABLE, exit.get())
    }

    /** 079 US6, per fixture app: a paused app is listed with its state, a running one stays as it was. */
    @Test
    fun `apps lists a paused app as paused, in every fixture, and --json carries the state`() {
        for (pkg in io.yamsergey.dta.testing.FIXTURE_PACKAGES) {
            outBytes.reset()
            daemon.ops.appInfos = listOf(
                io.yamsergey.dta.protocol.ops.AppInfo("com.example.shop", true),
                io.yamsergey.dta.protocol.ops.AppInfo(pkg, false, state = "paused"),
            )
            assertEquals(0, dta("apps"), stderr)
            val lines = stdout.lines().filter { it.isNotBlank() }
            assertEquals("com.example.shop  foreground", lines[0], pkg)
            assertEquals("$pkg  paused by Android in the background — open it to resume", lines[1], pkg)
            outBytes.reset()
            assertEquals(0, dta("--json", "apps"), stderr)
            val apps = DtaJson.parseToJsonElement(stdout.trim()).jsonObject["result"]!!.jsonObject["apps"]!!.jsonArray
            assertEquals(listOf("running", "paused"), apps.map { it.jsonObject["state"]!!.jsonPrimitive.content }, pkg)
        }
    }

    @Test
    fun `apps watch says paused and resumed, the snapshot lists a paused app`() {
        daemon.ops.appInfos = listOf(
            io.yamsergey.dta.protocol.ops.AppInfo("com.example.shop", true),
            io.yamsergey.dta.protocol.ops.AppInfo("com.example.news", false, state = "paused"),
        )
        val watch = kotlin.concurrent.thread { dta("-d", "emulator-5554", "apps", "watch") }
        waitFor { "Watching app connections" in stderr }
        daemon.ops.appEventFlow.tryEmit(io.yamsergey.dta.protocol.ops.AppConnectionEvent("emulator-5554", "com.example.shop", "paused", "frozen by Android in the background"))
        daemon.ops.appEventFlow.tryEmit(io.yamsergey.dta.protocol.ops.AppConnectionEvent("emulator-5554", "com.example.shop", "resumed"))
        waitFor { "resumed" in stdout }
        daemon.close()
        watch.join(5_000)
        val lines = stdout.lines().filter { it.isNotBlank() }
        assertTrue(lines[0].endsWith("emulator-5554  com.example.shop  running (foreground)"), lines[0])
        assertTrue(lines[1].endsWith("emulator-5554  com.example.news  paused: frozen by Android in the background"), lines[1])
        assertTrue(lines[2].endsWith("emulator-5554  com.example.shop  paused: frozen by Android in the background"), lines[2])
        assertTrue(lines[3].endsWith("emulator-5554  com.example.shop  resumed"), lines[3])
    }

    /** 079 FR-008: a live command on a paused app prints the paused sentence, with no "built with DTA" and the not-available exit. */
    @Test
    fun `a live command on a paused app prints the paused text, in every fixture`() {
        for (pkg in io.yamsergey.dta.testing.FIXTURE_PACKAGES) {
            outBytes.reset(); errBytes.reset()
            daemon.ops.layoutFailure = io.yamsergey.dta.daemon.adb.AppPausedException(pkg)
            assertEquals(ExitCodes.NOT_AVAILABLE, dta("-a", pkg, "layout"), pkg)
            assertTrue(
                "$pkg is paused by Android in the background (cached). It resumes when the app is opened; network history is still answered from the copy." in stderr,
                "$pkg: $stderr",
            )
            assertFalse("built with DTA" in stderr, stderr)
        }
    }

    @Test
    fun `apps watch json prints each event as one JSON line`() {
        val watch = kotlin.concurrent.thread { dta("--json", "apps", "watch") }
        waitFor { stdout.lines().any { it.startsWith("{") } }
        daemon.ops.appEventFlow.tryEmit(io.yamsergey.dta.protocol.ops.AppConnectionEvent("emulator-5554", "com.example.shop", "ended"))
        waitFor { "ended" in stdout }
        daemon.close()
        watch.join(5_000)
        val event = DtaJson.parseToJsonElement(stdout.lines().first { "ended" in it }).jsonObject
        assertEquals("ended", event["state"]!!.jsonPrimitive.content)
        assertEquals("com.example.shop", event["app"]!!.jsonPrimitive.content)
    }

    @Test
    fun `network watch says when another client cleared the history`() {
        val watch = kotlin.concurrent.thread { dta("-d", "emulator-5554", "-a", "com.example.shop", "network", "watch") }
        waitFor { "Watching network traffic" in stderr }
        kotlinx.coroutines.runBlocking { daemon.connect(io.yamsergey.dta.protocol.ops.ClientKind.MCP).client.call("network.clear", kotlinx.serialization.json.buildJsonObject {
            put("device", kotlinx.serialization.json.JsonPrimitive("emulator-5554")); put("app", kotlinx.serialization.json.JsonPrimitive("com.example.shop"))
        }) }
        waitFor { "cleared" in stdout }
        daemon.close()
        watch.join(5_000)
        assertTrue("History cleared by mcp: 3 entries removed." in stdout, stdout)
    }

    /** D-079 (071 FR-004): a fresh daemon that has not read the journal yet says the current run is not known yet. */
    @Test
    fun `network watch before the journal is read says the current run is not known yet`() {
        daemon.ops.runNotKnownYet = true
        val plain = kotlin.concurrent.thread { dta("-d", "emulator-5554", "-a", "com.example.shop", "network", "watch") }
        waitFor { "Watching network traffic" in stderr }
        assertTrue("Watching network traffic of the app's current run (not known yet: the app's history is still being read); Ctrl-C to stop." in stderr, stderr)
        daemon.close()
        plain.join(5_000)
    }

    /** D-079 (071 FR-004): network watch states its scope, the current run by default; --archive widens it to every run. */
    @Test
    fun `network watch states its scope and --archive widens it`() {
        assertTrue("--archive" in Cli(runner = { _, _, _ -> 0 }, mcp = { 0 }).parameterNames(listOf("network", "watch")))
        val plain = kotlin.concurrent.thread { dta("-d", "emulator-5554", "-a", "com.example.shop", "network", "watch") }
        waitFor { "Watching network traffic" in stderr }
        assertTrue("Watching network traffic of the app's current run (1 234 earlier entries kept; add --archive to include earlier runs); Ctrl-C to stop." in stderr, stderr)
        assertEquals(false, daemon.ops.watchScopes.last().archive)
        errBytes.reset()
        val archive = kotlin.concurrent.thread { dta("-d", "emulator-5554", "-a", "com.example.shop", "network", "watch", "--archive") }
        waitFor { "Watching network traffic" in stderr }
        assertTrue("Watching network traffic of every run; Ctrl-C to stop." in stderr, stderr)
        assertEquals(true, daemon.ops.watchScopes.last().archive)
        daemon.close()
        plain.join(5_000); archive.join(5_000)
    }

    /** D-079 (071 FR-004 in --json too): the first line is the subscription's answer, with its scope; events follow. */
    @Test
    fun `network watch --json prints the scope first, then the events`() {
        val watch = kotlin.concurrent.thread { dta("--json", "-d", "emulator-5554", "-a", "com.example.shop", "network", "watch") }
        waitFor { stdout.lines().any { it.startsWith("{") } }
        daemon.ops.events.tryEmit(io.yamsergey.dta.protocol.network.NetworkEntryEvent(
            io.yamsergey.dta.protocol.network.HttpEntry("r1-1:9", "r1-1", 1_700_000_009_000, "okhttp3", method = "GET", url = "https://api.example.com/p", state = io.yamsergey.dta.protocol.network.HttpState.COMPLETE, status = 200),
            io.yamsergey.dta.protocol.network.EntryChange.CREATED,
        ))
        waitFor { "r1-1:9" in stdout }
        daemon.close()
        watch.join(5_000)
        val lines = stdout.lines().filter { it.isNotBlank() }
        val first = DtaJson.decodeFromString(Selected.serializer(), lines[0])
        val result = first.result.jsonObject
        assertEquals("false", result["archive"]!!.jsonPrimitive.content, lines[0])
        val scope = DtaJson.decodeFromJsonElement(io.yamsergey.dta.protocol.network.HistoryScope.serializer(), result["scope"]!!)
        assertEquals(false, scope.archive)
        assertEquals(1_234L, scope.outside)
        assertEquals("emulator-5554", first.selection!!.device)
        assertTrue("r1-1:9" in lines[1], lines[1])
    }

    /** D-003, 072: network watch has no --redact; the CLI is an agent kind, so its rows are masked while the agents' setting is on. */
    @Test
    fun `network watch prints masked entries`() {
        assertTrue("--redact" !in Cli(runner = { _, _, _ -> 0 }, mcp = { 0 }).parameterNames(listOf("network", "watch")))
        val watch = kotlin.concurrent.thread { dta("-d", "emulator-5554", "-a", "com.example.shop", "network", "watch") }
        waitFor { "Watching network traffic" in stderr }
        daemon.ops.events.tryEmit(io.yamsergey.dta.protocol.network.NetworkEntryEvent(
            io.yamsergey.dta.protocol.network.HttpEntry("r1-1:9", "r1-1", 1_700_000_009_000, "okhttp3", method = "GET", url = "https://api.example.com/p?page=2&access_token=SEED-QUERY-123",
                state = io.yamsergey.dta.protocol.network.HttpState.COMPLETE, status = 200),
            io.yamsergey.dta.protocol.network.EntryChange.CREATED,
        ))
        waitFor { "page=2" in stdout }
        daemon.close()
        watch.join(5_000)
        assertFalse("SEED-QUERY-123" in stdout + stderr, stdout)
    }

    private fun waitFor(check: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!check()) {
            check(System.currentTimeMillis() < deadline) { "timed out; stdout=$stdout stderr=$stderr" }
            Thread.sleep(20)
        }
    }

    /** D-418: a command that fails says so in one sentence, never with a stack trace. */
    @Test
    fun `a request the daemon does not answer is one sentence`() {
        val said = java.io.ByteArrayOutputStream()
        val cli = Cli(
            runner = { _, _, _ -> kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeout(1) { kotlinx.coroutines.delay(1_000) } }; 0 },
            mcp = { 0 },
            err = java.io.PrintStream(said),
        )
        val code = runCatching { cli.run(arrayOf("network", "export", "-o", "x.har")) }
        assertTrue(code.isSuccess, "${code.exceptionOrNull()}")
        assertTrue(code.getOrThrow() != 0)
        val text = said.toString().trim()
        assertTrue(text.lines().size == 1 && text.endsWith(".") && "Exception" !in text, text)
    }
}
