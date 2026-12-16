package io.yamsergey.dta.studio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.awt.Component
import java.awt.Container
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath

/** Feature 028 US5: the Runtime tab against canned daemon answers; pictures go to build/body-views/. */
class RuntimePanelRenderTest : BasePlatformTestCase() {
    private val out = File("build/body-views").apply { mkdirs() }
    private var otherApp = false
    private val calls = mutableListOf<Pair<String, JsonObject>>()

    private fun answer(op: String, params: JsonObject): JsonObject = Json.parseToJsonElement(
        when (op) {
            "runtime.navigation" -> """{"hosts":[{"id":"c1","kind":"navigation","backStack":[{"route":"catalog"},{"route":"product/{id}","arguments":{"id":"42"}}],
                "graph":{"navigator":"navigation","children":[{"route":"catalog","id":1,"navigator":"composable","start":true},{"route":"product/{id}","id":2,"navigator":"composable","arguments":["id"]}]}}]}"""
            "runtime.viewmodels" -> """{"viewModels":[{"id":"v1","className":"app.CartViewModel","owner":"activity MainActivity","properties":[
                {"path":"state","kind":"stateflow","type":"CartState","value":{"items":2,"coupon":null},"editable":true},
                {"path":"banner","kind":"livedata","type":"String","value":"Welcome","editable":true}],
                "savedState":[{"path":"step","kind":"savedstate","type":"Integer","value":1,"editable":true}]}]}"""
            "runtime.functions" -> """{"functions":[{"id":"cart.clear","source":"dta-state","description":"Empty the cart","invocable":true}]}"""
            "runtime.vm.set", "runtime.saved.set" -> """{"store":"viewmodel v1","change":"set","access":"live"}"""
            "runtime.threads" -> """{"threads":[
                {"id":1,"name":"FinalizerDaemon","state":"waiting","daemon":true,"priority":5,"stack":["java.lang.Object.wait(Native Method)","java.lang.Daemons${'$'}FinalizerDaemon.runInternal(Daemons.java:331)"]},
                {"id":2,"name":"binder:1_1","state":"runnable","daemon":false,"priority":5},
                {"id":3,"name":"dta-sidekick-accept","state":"runnable","daemon":true,"priority":5,"stack":["android.net.LocalServerSocket.accept(LocalServerSocket.java:93)"]},
                {"id":4,"name":"main","state":"runnable","daemon":false,"priority":5,"group":"main","stack":["android.os.MessageQueue.nativePollOnce(Native Method)","android.os.Looper.loop(Looper.java:317)","android.app.ActivityThread.main(ActivityThread.java:8705)"]},
                {"id":5,"name":"sync","state":"blocked","daemon":false,"priority":5,"group":"main","stack":["java.io.FileOutputStream.write(FileOutputStream.java:1)","com.example.shop.Sync.flush(Sync.kt:42)","java.lang.Thread.run(Thread.java:1012)"]}]}"""
            "runtime.di" -> if (otherApp) """{"graphs":[{"framework":"koin","name":"Koin","bindings":[{"type":"app.BrokerApi","name":"brokerApi","kind":"singleton","id":"0.0"}]}]}""" else """{"graphs":[
                {"framework":"metro","name":"AppGraph 35db0f5","bindings":[
                  {"type":"io.ktor.client.HttpClient","name":"httpClient","runtimeType":"io.ktor.client.HttpClient","created":true,"kind":"singleton","id":"0.0"},
                  {"type":"app.data.WeatherApi","name":"weatherApi","runtimeType":"app.data.WeatherApi","created":true,"kind":"singleton","id":"0.1","dependsOn":["0.0","0.5"]},
                  {"type":"app.db.WeatherDb","name":"database","runtimeType":"app.db.WeatherDbImpl","created":true,"kind":"singleton","id":"0.2","dependsOn":["0.6"]},
                  {"type":"app.data.Settings","name":"settings","runtimeType":"app.data.Settings","created":true,"kind":"singleton","id":"0.3"},
                  {"type":"app.data.ForecastRepository","name":"forecastRepository","runtimeType":"app.data.ForecastRepository","created":true,"kind":"singleton","id":"0.4","dependsOn":["0.1","0.2","0.3"]},
                  {"type":"java.lang.String","name":"baseUrl","kind":"factory","id":"0.5"},
                  {"type":"android.app.Application","name":"appInstance","runtimeType":"app.WeatherApp","created":true,"kind":"instance","id":"0.6"},
                  {"type":"app.data.AlertsClient","name":"alertsClient","kind":"singleton","id":"0.7"}]},
                {"framework":"metro","name":"viewmodel ForecastViewModel 1d2 (constructor)","bindings":[
                  {"type":"java.lang.String","name":"placeId","runtimeType":"java.lang.String","created":true,"kind":"assisted","id":"1.0"},
                  {"type":"app.data.ForecastRepository","name":"repository","runtimeType":"app.data.ForecastRepository","created":true,"kind":"injected","id":"1.1","dependsOn":["0.4"]}]}]}"""
            "runtime.memory" -> """{"javaUsedBytes":12582912,"javaMaxBytes":268435456,"javaFreeBytes":0,"nativeAllocatedBytes":4194304,"nativeHeapBytes":0,"pssKb":81920,"gcCount":7,"gcTimeMs":35}"""
            else -> error(op)
        },
    ).jsonObject.also { calls += op to params }

    private fun panel() = RuntimePanel(project, CoroutineScope(Dispatchers.Unconfined), ui = { it.run() }) { op, params -> answer(op, params) }

    private fun layout(c: Component) { c.doLayout(); (c as? Container)?.components?.forEach(::layout) }
    private fun render(c: Component, name: String) {
        c.setSize(1000, 420)
        layout(c)
        val image = BufferedImage(1000, 420, BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        try { c.paint(g) } finally { g.dispose() }
        ImageIO.write(image, "png", File(out, "$name.png"))
    }

    private fun select(p: RuntimePanel, label: String) {
        val root = p.tree.model.root as DefaultMutableTreeNode
        val node = root.depthFirstEnumeration().toList().map { it as DefaultMutableTreeNode }.first { it.userObject.toString().contains(label) }
        p.tree.selectionPath = TreePath(node.path)
    }

    fun `test a ViewModel's properties are edited in place as JSON, saved state too`() {
        val p = panel()
        p.load()
        select(p, "CartViewModel")
        assertEquals(3, p.propsTable.rowCount)
        render(p, "runtime-viewmodel")
        p.propsTable.model.setValueAt("{\"items\":0,\"coupon\":\"X\"}", 0, 2)
        assertEquals(listOf("v1", "state", "{\"items\":0,\"coupon\":\"X\"}"), listOf("viewModel", "path", "value").map { (calls.last { it.first == "runtime.vm.set" }.second[it] as JsonPrimitive).content })
        p.propsTable.model.setValueAt("3", 2, 2)
        assertEquals("step", (calls.last { it.first == "runtime.saved.set" }.second["key"] as JsonPrimitive).content)
        p.propsTable.model.setValueAt("not json", 1, 2)
        assertEquals(1, calls.count { it.first == "runtime.vm.set" })
    }

    /** 077 D2: the plugin's own connection gets detailed values by kind; the tab asks for no form or fields, and shows values whole. */
    fun `test the ViewModel listing is asked for without a form and its values are shown whole`() {
        val p = panel()
        p.load()
        select(p, "CartViewModel")
        val asked = calls.filter { it.first == "runtime.viewmodels" }.map { it.second }
        assertTrue(asked.toString(), asked.isNotEmpty() && asked.all { it.isEmpty() })
        assertEquals(3, p.propsTable.rowCount)
    }

    fun `test the navigation host and memory show as text with their actions`() {
        val p = panel()
        p.load()
        select(p, "product/{id}")
        render(p, "runtime-navigation")
        select(p, "MEMORY")
        render(p, "runtime-memory")
    }

    // D-295: the status line next to Refresh describes the section shown; Memory has its own line, so this one is empty there.
    fun `test the status line says nothing of another section while Memory is shown`() {
        val p = panel()
        p.load()
        select(p, "THREADS")
        assertTrue(p.statusLine, p.statusLine.contains("thread"))
        select(p, "MEMORY")
        assertTrue("'${p.statusLine}'", p.statusLine.isBlank())
    }

    fun `test an instance links to its exact ViewModel and navigation host`() {
        val p = panel()
        p.load()
        p.openLinked(io.yamsergey.dta.present.data.MemoryRows.Target.VIEWMODELS, "v1")
        assertTrue((p.tree.lastSelectedPathComponent as DefaultMutableTreeNode).userObject.toString().contains("CartViewModel"))
        assertEquals("app.CartViewModel", p.currentViewModelClass)
        p.openLinked(io.yamsergey.dta.present.data.MemoryRows.Target.NAVIGATION, "c1")
        assertTrue((p.tree.lastSelectedPathComponent as DefaultMutableTreeNode).userObject.toString().contains("product"))
        p.openLinked(io.yamsergey.dta.present.data.MemoryRows.Target.ACTIVITIES, "a1")
        assertEquals("Activities", (p.tree.lastSelectedPathComponent as DefaultMutableTreeNode).userObject.let { it.toString().lowercase().replaceFirstChar { c -> c.uppercase() } })
    }

    fun `test the selected value is shown formatted below the table and edited there`() {
        val p = panel()
        p.load()
        select(p, "CartViewModel")
        assertEquals("All properties of CartViewModel", p.valueView.header)
        render(p, "runtime-viewmodel-whole")
        assertEquals("{2} {\"items\":2,\"coupon\":null}", p.propsTable.getValueAt(0, 2))
        assertFalse(p.propsTable.model.isCellEditable(0, 2))
        assertTrue(p.propsTable.model.isCellEditable(1, 2))
        p.propsTable.setRowSelectionInterval(0, 0)
        assertEquals("state · stateflow · CartState · editable", p.valueView.header)
        render(p, "runtime-viewmodel-value")
        p.valueView.select(io.yamsergey.dta.studio.ui.JsonValueView.Mode.GRAPH)
        render(p, "runtime-viewmodel-graph")
        p.valueView.select(io.yamsergey.dta.studio.ui.JsonValueView.Mode.FORMATTED)
        p.valueView.beginEdit()
        assertTrue(p.valueView.isEditing)
        render(p, "runtime-viewmodel-edit")
        p.valueView.submit("{\n  \"items\": 5,\n  \"coupon\": \"X\"\n}")
        assertEquals("{\"items\":5,\"coupon\":\"X\"}", (calls.last { it.first == "runtime.vm.set" }.second["value"] as JsonPrimitive).content)
        assertEquals(0, p.propsTable.selectedRow)
        val before = calls.size
        p.valueView.beginEdit()
        p.valueView.submit("{ items: ")
        assertEquals(before, calls.size)
    }

    fun `test threads are grouped with a health line and the chosen thread's stack beside them`() {
        val p = panel()
        p.load()
        select(p, "THREADS")
        val v = p.threadsView
        assertEquals("Main thread idle (waiting for messages). 1 thread blocked: sync.", v.health.text)
        val shown = (0 until v.tree.rowCount).map { v.tree.getPathForRow(it).lastPathComponent.toString() }
        // App open (main first, then sync), System and DTA closed.
        assertEquals(5, shown.size)
        assertTrue("$shown", shown[0].contains("App") && shown[1].contains("main") && shown[2].contains("sync") && shown[3].contains("System") && shown[4].contains("DTA"))
        v.tree.setSelectionRow(2)
        assertEquals("sync · blocked · priority 5 · group main", v.stackHeader.text)
        assertEquals(3, v.stack.model.size)
        render(p, "runtime-threads")
    }

    fun `test the section is called Dependency injection wherever the user reads it`() {
        val p = panel()
        p.load()
        val root = p.tree.model.root as DefaultMutableTreeNode
        val labels = (0 until root.childCount).map { i ->
            val c = p.tree.cellRenderer.getTreeCellRendererComponent(p.tree, root.getChildAt(i), false, false, false, i, false)
            (c as com.intellij.ui.SimpleColoredComponent).getCharSequence(false).toString()
        }
        assertTrue("$labels", "Dependency injection" in labels)
        assertFalse("$labels", "DI" in labels)
        @Suppress("UNCHECKED_CAST") val combo = p.sectionBox as javax.swing.JComboBox<Any?>
        val shown = (0 until combo.itemCount).map { i ->
            (combo.renderer.getListCellRendererComponent(javax.swing.JList<Any?>(), combo.getItemAt(i), i, false, false) as javax.swing.JLabel).text
        }
        assertTrue("$shown", "Dependency injection" in shown && "DI" !in shown)
    }

    fun `test DI is a tree with the chosen binding's links, its neighbours and the whole graph drawn`() {
        val p = panel()
        p.load()
        select(p, "DI")
        val v = p.diView
        assertTrue(v.summary, v.summary.startsWith("2 graphs, 10 bindings"))
        v.select("0.4")
        assertEquals(listOf("WeatherApi", "WeatherDb", "Settings"), (0 until v.dependsOn.size()).map { v.dependsOn[it].title })
        assertEquals(listOf("repository"), (0 until v.usedBy.size()).map { v.usedBy[it].binding.name })
        render(p, "runtime-di-details")
        v.mode(DiView.Mode.NEIGHBOURS)
        render(p, "runtime-di-neighbours")
        v.mode(DiView.Mode.WHOLE)
        render(p, "runtime-di-whole")
    }

    fun `test switching the app clears DI and reads the new app's graph (D-103)`() {
        val p = panel()
        p.load()
        select(p, "DI")
        assertTrue(p.diView.summary, p.diView.summary.startsWith("2 graphs, 10 bindings"))
        otherApp = true
        p.load()
        // The DI section was open: it is read again, for the new app, and nothing of the old graph is left.
        assertEquals("1 graph, 1 binding, 0 created", p.diView.summary)
        assertEquals(listOf("brokerApi"), (0 until p.diView.tree.rowCount).map { p.diView.tree.getPathForRow(it).lastPathComponent.toString() }.filter { it.contains("brokerApi") }.map { "brokerApi" })
        assertFalse((0 until p.diView.tree.rowCount).any { p.diView.tree.getPathForRow(it).lastPathComponent.toString().contains("Forecast") })
    }

    fun `test the status line counts in the right number`() {
        val p = panel()
        p.load()
        assertEquals("1 navigation host, 1 ViewModel.", p.statusLine)
    }
}
