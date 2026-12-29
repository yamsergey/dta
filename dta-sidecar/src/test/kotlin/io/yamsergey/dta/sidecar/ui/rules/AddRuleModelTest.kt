package io.yamsergey.dta.sidecar.ui.rules

import io.yamsergey.dta.present.core.rules.FailMode
import io.yamsergey.dta.present.core.rules.RuleAction
import io.yamsergey.dta.present.core.rules.RuleDuration
import io.yamsergey.dta.present.core.rules.TargetKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Add rule sheet's choices and the rule they make (feature 081, FR-030, FR-030a). */
class AddRuleModelTest {

    private val url = "http://127.0.0.1:8090/weather/places?q=osl"

    @Test
    fun `from a request the targets are this url, its path with any query and its host`() {
        val m = AddRuleModel.forHttp("GET", url)
        assertEquals(listOf(TargetKind.EXACT_URL, TargetKind.PATH_ANY_QUERY, TargetKind.HOST), m.targets.map { it.kind })
        assertEquals(listOf("This URL", "/weather/places", "127.0.0.1:8090"), m.targets.map { it.label })
        assertEquals("GET 127.0.0.1:8090/weather/places?*", m.targets[1].summary)
        assertEquals(1, m.targetIndex, "the path is the usual choice")
    }

    @Test
    fun `a new rule offers the actions of what its address is, http or socket`() {
        val m = AddRuleModel.blank(socket = false)
        m.address = "wss://api.test/feed?k=1"
        assertEquals(true, m.socket)
        assertEquals(listOf("Delay messages", "Drop connection", "Pause stream"), m.actions.map { it.label })
        assertEquals(AddRuleModel.Kind.DELAY_MESSAGES, m.kind)
        assertEquals("Next message", m.durationLabels.first())
        assertEquals(RuleAction.DelayMessages(2000), m.rule()!!.action)
        m.address = "ws://api.test/feed"
        m.select(AddRuleModel.Kind.PAUSE_STREAM)
        m.address = "https://api.test/feed"
        assertEquals("Delay", m.actions.first().label)
        assertEquals(AddRuleModel.Kind.DELAY, m.kind)
        assertEquals("GET", AddRuleModel.forHttp("GET", url).also { it.address = url }.rule()!!.target.method)
    }

    @Test
    fun `a request offers delay, slow network, error, fail and offline`() {
        assertEquals(listOf("Delay", "Slow network", "Error", "Fail", "Offline"), AddRuleModel.forHttp("GET", url).actions.map { it.label })
    }

    @Test
    fun `a socket offers delay messages, drop connection and pause stream, same targets`() {
        val m = AddRuleModel.forSocket("wss://ws.example.test/v2?token=x")
        assertEquals(listOf("Delay messages", "Drop connection", "Pause stream"), m.actions.map { it.label })
        assertEquals(listOf(TargetKind.EXACT_URL, TargetKind.PATH_ANY_QUERY, TargetKind.HOST), m.targets.map { it.kind })
        assertTrue(m.socket)
    }

    @Test
    fun `delay takes a ready value or a custom one and makes the rule`() {
        val m = AddRuleModel.forHttp("GET", url)
        m.select(AddRuleModel.Kind.DELAY)
        assertEquals(listOf("0.5 s", "1.5 s", "3 s", "10 s"), m.presets().map { it.label })
        m.choose(1)
        m.duration = RuleDuration.UNTIL_OFF
        val rule = m.rule()!!
        assertEquals(RuleAction.Delay(1500), rule.action)
        assertEquals(TargetKind.PATH_ANY_QUERY, rule.target.kind)
        assertEquals("http://127.0.0.1:8090/weather/places", rule.target.value)
        assertEquals("GET", rule.target.method)
        m.custom("2.5")
        assertEquals(RuleAction.Delay(2500), m.rule()!!.action)
        m.custom("soon")
        assertNull(m.rule(), "a value that is not a number makes no rule")
    }

    @Test
    fun `slow network values are in KB per second`() {
        val m = AddRuleModel.forHttp("GET", url)
        m.select(AddRuleModel.Kind.SLOW)
        m.choose(1)
        assertEquals(RuleAction.Slow(51_200), m.rule()!!.action)
    }

    @Test
    fun `error takes a status and a body`() {
        val m = AddRuleModel.forHttp("GET", url)
        m.select(AddRuleModel.Kind.ERROR)
        assertEquals(listOf("400", "401", "404", "429", "500", "503"), m.presets().map { it.label })
        m.choose(5)
        assertEquals(RuleAction.Error(503), m.rule()!!.action)
        assertEquals("""{"error":"Service unavailable"}""", m.body)
        m.body = "gone"
        assertEquals(RuleAction.Error(503, "application/json", "gone"), m.rule()!!.action)
        m.custom("418")
        assertEquals(418, (m.rule()!!.action as RuleAction.Error).status)
    }

    @Test
    fun `each status has its own body until one is typed`() {
        val m = AddRuleModel.forHttp("GET", url)
        m.select(AddRuleModel.Kind.ERROR)
        val expected = listOf("Bad request", "Unauthorized", "Not found", "Too many requests", "Internal server error", "Service unavailable")
        expected.forEachIndexed { i, words ->
            m.choose(i)
            assertEquals("""{"error":"$words"}""", m.body)
            assertEquals("""{"error":"$words"}""", (m.rule()!!.action as RuleAction.Error).body)
        }
        m.custom("418")
        assertEquals("""{"error":"Error 418"}""", m.body)
        m.body = m.body // the field saying the default back is not typing
        m.choose(2)
        assertEquals("""{"error":"Not found"}""", m.body)
        m.body = "mine"
        m.choose(1)
        assertEquals("mine", (m.rule()!!.action as RuleAction.Error).body)
    }

    @Test
    fun `fail is a dropped connection or a timeout`() {
        val m = AddRuleModel.forHttp("GET", url)
        m.select(AddRuleModel.Kind.FAIL)
        assertEquals(listOf("Connection dropped", "Timeout"), m.presets().map { it.label })
        m.choose(0)
        assertEquals(RuleAction.Fail(FailMode.DROPPED), m.rule()!!.action)
        m.choose(1)
        assertEquals(RuleAction.Fail(FailMode.TIMEOUT), m.rule()!!.action)
    }

    @Test
    fun `offline has no value and no target`() {
        val m = AddRuleModel.forHttp("GET", url)
        m.select(AddRuleModel.Kind.OFFLINE)
        assertTrue(m.presets().isEmpty())
        assertEquals(RuleAction.Offline, m.rule()!!.action)
        assertTrue(m.targetApplies.not(), "offline acts on every request")
    }

    @Test
    fun `socket rules`() {
        val m = AddRuleModel.forSocket("wss://ws.example.test/v2")
        m.select(AddRuleModel.Kind.DELAY_MESSAGES)
        assertEquals(listOf("0.5 s", "2 s", "5 s"), m.presets().map { it.label })
        m.choose(1)
        assertEquals(RuleAction.DelayMessages(2000), m.rule()!!.action)
        m.select(AddRuleModel.Kind.PAUSE_STREAM)
        assertEquals(listOf("10 s", "30 s", "60 s"), m.presets().map { it.label })
        m.choose(0)
        assertEquals(RuleAction.PauseStream(10_000), m.rule()!!.action)
        m.select(AddRuleModel.Kind.DROP_CONNECTION)
        assertEquals(RuleAction.DropConnection, m.rule()!!.action)
        assertNull(m.rule()!!.target.method, "a socket has no method")
    }

    @Test
    fun `the duration labels follow the kind of rule`() {
        assertEquals(listOf("Next request", "Until turned off"), AddRuleModel.forHttp("GET", url).durationLabels)
        assertEquals(listOf("Next message", "Until turned off"), AddRuleModel.forSocket("wss://h/x").durationLabels)
    }

    @Test
    fun `a host rule has no method`() {
        val m = AddRuleModel.forHttp("GET", url)
        m.targetIndex = 2
        m.select(AddRuleModel.Kind.DELAY)
        m.choose(1)
        assertNull(m.rule()!!.target.method)
    }

    @Test
    fun `a new rule without a request asks for an address`() {
        val m = AddRuleModel.blank(socket = false)
        assertTrue(m.targets.isEmpty())
        m.select(AddRuleModel.Kind.DELAY)
        m.choose(1)
        assertNull(m.rule(), "no address yet")
        m.address = "http://127.0.0.1:8090/weather/forecast/oslo?x=1"
        assertEquals(listOf(TargetKind.EXACT_URL, TargetKind.PATH_ANY_QUERY, TargetKind.HOST), m.targets.map { it.kind })
        assertEquals("http://127.0.0.1:8090/weather/forecast/oslo", m.rule()!!.target.value)
        m.address = "not a url"
        assertNull(m.rule())
    }

    @Test
    fun `a new rule with a typed address is for any method`() {
        val m = AddRuleModel.blank(socket = false)
        m.address = "http://127.0.0.1:8090/weather/forecast/oslo"
        assertNull(m.rule()!!.target.method, "nothing on the sheet names a method, so the rule must not take one")
        assertEquals("127.0.0.1:8090/weather/forecast/oslo?*", m.targets[1].summary)
    }

    @Test
    fun `the summary says the address as it is`() {
        val m = AddRuleModel.forHttp("GET", "https://api.example.test/v1/list?token=abcdefghijklmnop")
        assertEquals("GET api.example.test/v1/list?token=abcdefghijklmnop", m.targets[0].summary)
        m.targetIndex = 0
        m.select(AddRuleModel.Kind.DELAY)
        m.choose(0)
        assertEquals("https://api.example.test/v1/list?token=abcdefghijklmnop", m.rule()!!.target.value)
    }

    @Test
    fun `an address without a scheme is told how to start, not that none was given`() {
        val model = AddRuleModel.blank(socket = false)
        assertEquals("Give the address the rule is for.", model.missing())
        for (typed in listOf("api.example.com/v1", "127.0.0.1:8090/weather", "ftp://host/x")) {
            model.address = typed
            assertEquals("Start the address with https:// or wss://.", model.missing(), typed)
        }
        model.address = "https://"
        assertEquals("Give the address the rule is for.", model.missing())
        model.address = "http://127.0.0.1:8090/weather"
        model.custom("x")
        assertEquals("Choose a value.", model.missing())
        model.select(AddRuleModel.Kind.OFFLINE)
        model.address = null
        assertEquals("Choose a value.", model.missing(), "Offline asks for no address")
    }
}
