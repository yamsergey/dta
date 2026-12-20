package io.yamsergey.dta.present.network

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Feature 079 (C1): the Initiator as rows: app frames by place, library runs folded, nothing cut. */
class InitiatorRowsTest {
    private val fixtures = listOf("weather-hilt", "weather-metro", "broker-koin", "channel-fixture", "plain-app")

    /** Every initiator the fixtures answered: (file, view). */
    private val all: List<Pair<String, InitiatorView>> = fixtures.flatMap { fx ->
        val dir = File(javaClass.getResource("/canned/079/$fx/network-entries")!!.toURI())
        dir.listFiles { f -> f.name.endsWith(".json") }!!.sortedBy { it.name }.mapNotNull { f ->
            val result = Json.parseToJsonElement(f.readText()).jsonObject["result"] as JsonObject
            EntryDetail.of(result).initiator?.let { "$fx/${f.name}" to it }
        }
    }

    private fun frame(cls: String, method: String, file: String? = null, line: Int? = null, app: Boolean = true, first: Boolean = false) =
        FrameLine(FrameText.of(cls, method, file, line), app, first, cls, method, file, line)

    private fun view(vararg frames: FrameLine, truncated: Int? = null) = InitiatorView("main · enqueue", frames.toList(), null, truncated)

    private fun appNames(v: InitiatorView) = InitiatorRows.of(v, showAll = false).filterIsInstance<InitiatorRow.App>().map { it.name }

    @Test
    fun `the fixtures give stacks of every kind`() {
        assertTrue(all.size >= 40, "initiators: ${all.size}")
        assertTrue(all.any { (_, v) -> v.frames.none { it.app } }, "a stack with no app frame")
        assertTrue(all.any { (_, v) -> v.truncated != null }, "a truncated stack")
        assertTrue(all.any { (_, v) -> v.frames.any { it.file == null } }, "a frame without file")
    }

    @Test
    fun `collapsed rows hold every frame once, runs of library frames are one row each`() {
        for ((name, v) in all) {
            val rows = InitiatorRows.of(v, showAll = false)
            val count = rows.sumOf { when (it) { is InitiatorRow.App -> 1; is InitiatorRow.Folded -> it.count; else -> 0 } }
            assertEquals(v.frames.size, count, name)
            val folds = rows.filterIsInstance<InitiatorRow.Folded>()
            assertTrue(folds.all { f -> f.frames.size == f.count && f.frames.none { it.app } }, name)
            // two folds never touch: a run is as long as it can be
            rows.zipWithNext().forEach { (a, b) -> assertTrue(!(a is InitiatorRow.Folded && b is InitiatorRow.Folded), "$name: adjacent folds") }
            // app frames keep their order
            assertEquals(v.frames.filter { it.app }.map { it.text }, rows.filterIsInstance<InitiatorRow.App>().map { it.full }, name)
        }
    }

    @Test
    fun `app names are class and method without package or compiler names`() {
        for ((name, v) in all) for (n in appNames(v)) {
            assertTrue(!Regex("""\b[a-z][a-z0-9_]*\.[a-z][a-z0-9_]*\.[A-Z]""").containsMatchIn(n), "$name: package in '$n'")
            assertTrue("invokeSuspend" !in n && "\$lambda" !in n && !Regex("""\$\d""").containsMatchIn(n) && "access$" !in n, "$name: compiler name in '$n'")
            assertTrue(n.isNotBlank() && !n.startsWith(".") && !n.endsWith("."), "$name: '$n'")
        }
    }

    @Test
    fun `names of the fixtures' own frames`() {
        val names = all.flatMap { (_, v) -> v.frames.filter { it.app }.map { InitiatorRows.nameOf(it) } }.toSet()
        for (expected in listOf(
            "PlacesViewModel.search { }", "PlacesViewModel.search", "PlacesRepository.search", "PlacesScreen { }", "\$Proxy2.places",
            "NetworkScreen.run { }", "NetworkScreen.queryBurst", "MainActivity.onCreate { }", "MainActivity.fetch", "WeatherNav { }",
            "ForecastRepository.forecast { }", "ForecastViewModel.<init>", "MainActivity.radar", "network { }",
        )) assertTrue(expected in names, "'$expected' not among $names")
    }

    @Test
    fun `lambda and facade forms`() {
        fun n(cls: String, m: String) = InitiatorRows.nameOf(frame(cls, m, "F.kt", 1))
        assertEquals("PlacesViewModel.search { }", n("a.b.PlacesViewModel\$search\$2", "invokeSuspend"))
        assertEquals("PlacesScreen { }", n("a.b.WeatherNavKt\$PlacesScreen\$2\$1\$1\$1\$1\$1", "invoke"))
        assertEquals("WeatherNav { }", n("a.b.WeatherNavKt", "WeatherNav\$lambda\$1\$1\$0\$0"))
        assertEquals("Foo { }", n("a.b.ComposableSingletons\$FooKt\$lambda-3", "invoke"))
        assertEquals("Foo", n("a.b.FooKt", "Foo"))
        assertEquals("NetworkScreen.run { }", n("a.NetworkScreen", "run\$lambda\$0"))
        assertEquals("MainActivity.radar", n("a.MainActivity", "access\$radar"))
        assertEquals("Repo.load", n("a.Repo", "load\$default"))
        assertEquals("Repo.<init>", n("a.Repo", "<init>"))
        assertEquals("Foo { }", n("a.Foo\$1", "invoke"))
        assertEquals("StateManager.open { }", n("a.Connection\$StateManager\$open\$1", "invoke"))
        assertEquals("StateManager.open", n("a.Connection\$StateManager", "open"))
        assertEquals("SwitchingProvider.create", n("a.DaggerC\$ViewModelCImpl\$SwitchingProvider\$1", "create"))
        assertEquals("DefinitionBuilder.on { }", n("a.StateMachine\$GraphBuilder\$DefinitionBuilder\$on\$1", "invoke"))
        assertEquals("NetworkScreen.okWsSession.onOpen", n("a.NetworkScreen\$okWsSession\$1", "onOpen"))
        assertEquals("\$Proxy2.places", n("\$Proxy2", "places"))
        assertEquals("Screen { }", n("a.ScreenKt\$Screen\$1\$bytes\$2", "invokeSuspend"))
    }

    @Test
    fun `a link is File and line, the file alone, or none`() {
        val rows = InitiatorRows.of(view(frame("a.A", "f", "A.kt", 12), frame("a.B", "g", "B.java"), frame("\$Proxy2", "places")), showAll = false).filterIsInstance<InitiatorRow.App>()
        assertEquals(listOf("A.kt:12", "B.java", null), rows.map { it.link })
        assertEquals("a.A.f(A.kt:12)", rows[0].full)
        assertEquals("\$Proxy2.places(Unknown Source)", rows[2].full)
    }

    @Test
    fun `a run of library frames names its count and the common two-segment package root`() {
        val v = view(
            frame("kotlinx.coroutines.scheduling.CoroutineScheduler", "runSafely", "C.kt", 1, app = false),
            frame("kotlinx.coroutines.DispatchedTask", "run", "D.kt", 2, app = false),
            frame("kotlin.coroutines.jvm.internal.BaseContinuationImpl", "resumeWith", "B.kt", 3, app = false),
            frame("a.Foo", "bar", "Foo.kt", 4),
        )
        val fold = InitiatorRows.of(v, showAll = false).first() as InitiatorRow.Folded
        assertEquals(3, fold.count)
        assertEquals("kotlinx.coroutines, …", fold.library)
        assertEquals("3 library frames · kotlinx.coroutines, …", fold.text)
        val one = InitiatorRows.of(view(frame("retrofit2.OkHttpCall", "enqueue", "O.java", 1, app = false), frame("a.Foo", "bar")), false).first() as InitiatorRow.Folded
        assertEquals("1 library frame · retrofit2", one.text)
        val same = InitiatorRows.of(view(frame("kotlinx.coroutines.A", "x", app = false), frame("kotlinx.coroutines.internal.B", "y", app = false)), false).first() as InitiatorRow.Folded
        assertEquals("2 library frames · kotlinx.coroutines", same.text)
    }

    @Test
    fun `generated glue folds into the run it touches and stands alone between app frames`() {
        val glue1 = frame("a.NetworkScreen", "\$r8\$lambda\$Kr0ca", "N.kt", null, app = false)
        val glue2 = frame("a.NetworkScreen\$\$ExternalSyntheticLambda0", "run", "D8\$\$SyntheticClass", null, app = false)
        val lib = frame("java.util.concurrent.ThreadPoolExecutor", "runWorker", "T.java", 1100, app = false)
        val v = view(frame("a.NetworkScreen", "syncGet", "N.kt", 143), glue1, glue2, lib)
        val rows = InitiatorRows.of(v, showAll = false)
        assertEquals(listOf("App", "Folded", "More"), rows.map { it::class.simpleName })
        val fold = rows[1] as InitiatorRow.Folded
        assertEquals("3 library frames · java.util", fold.text)
        val alone = InitiatorRows.of(view(frame("a.A", "x", "A.kt", 1), glue1, glue2, frame("a.B", "y", "B.kt", 2)), false)
        assertEquals("2 generated frames", (alone[1] as InitiatorRow.Folded).text)
        assertEquals(null, (alone[1] as InitiatorRow.Folded).library)
    }

    @Test
    fun `a stack with no app frame is one folded row`() {
        for ((name, v) in all.filter { (_, v) -> v.frames.none { it.app } }) {
            val rows = InitiatorRows.of(v, showAll = false)
            assertEquals(1, rows.filterIsInstance<InitiatorRow.Folded>().size, name)
            assertEquals(v.frames.size, (rows.first() as InitiatorRow.Folded).count, name)
        }
    }

    @Test
    fun `Show all lists every frame, an app row for each app frame and a library row for the rest`() {
        for ((name, v) in all) {
            val collapsed = InitiatorRows.of(v, showAll = false)
            val rows = InitiatorRows.of(v, showAll = true)
            val frames = rows.filter { it is InitiatorRow.App || it is InitiatorRow.Library }
            assertEquals(v.frames.size, frames.size, name)
            assertTrue(rows.none { it is InitiatorRow.Folded }, name)
            assertEquals(v.frames.map { it.text }, frames.map { (it as? InitiatorRow.App)?.full ?: (it as InitiatorRow.Library).full }, name)
            val more = rows.filterIsInstance<InitiatorRow.More>()
            val folded = collapsed.any { it is InitiatorRow.Folded }
            assertEquals(if (folded) listOf(InitiatorRow.More(v.frames.size, true)) else emptyList(), more, name)
            assertEquals(if (folded) listOf(InitiatorRow.More(v.frames.size, false)) else emptyList(), collapsed.filterIsInstance<InitiatorRow.More>(), name)
        }
        assertEquals("Show all 44 frames", InitiatorRow.More(44, false).text)
        assertEquals("Show fewer frames", InitiatorRow.More(44, true).text)
    }

    @Test
    fun `a clicked fold shows its frames in place`() {
        val v = all.first { (_, v) -> InitiatorRows.of(v, false).count { it is InitiatorRow.Folded } >= 2 }.second
        val rows = InitiatorRows.of(v, showAll = false, expanded = setOf(0))
        val firstFoldFrames = (InitiatorRows.of(v, false).first { it is InitiatorRow.Folded } as InitiatorRow.Folded).count
        assertEquals(InitiatorRows.of(v, false).size - 1 + firstFoldFrames, rows.size)
        assertEquals(InitiatorRows.of(v, false).count { it is InitiatorRow.Folded } - 1, rows.count { it is InitiatorRow.Folded })
    }

    @Test
    fun `the first app frame keeps its mark`() {
        for ((name, v) in all) {
            val firsts = InitiatorRows.of(v, false).filterIsInstance<InitiatorRow.App>().filter { it.first }
            assertEquals(v.frames.count { it.first && it.app }, firsts.size, name)
        }
        assertNull(InitiatorRows.of(view(), false).firstOrNull())
    }
}
