package io.yamsergey.dta.mcp

import io.yamsergey.dta.protocol.ops.AppInfo
import io.yamsergey.dta.protocol.ops.ClientKind
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.testing.FIXTURE_PACKAGES
import io.yamsergey.dta.testing.TestDaemon
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 079 US6: an agent sees a paused app as paused (apps_list), and a live tool on it says so at once. */
class McpPausedTest {
    @Test
    fun `apps_list carries the state of each app and a live tool on a paused app returns the paused text`() {
        TestDaemon().use { daemon ->
            val client = runBlocking { daemon.connect(ClientKind.MCP).client }
            val tools = McpTools(call = { op, params -> client.call(op, params) })
            for (pkg in FIXTURE_PACKAGES) {
                daemon.ops.appInfos = listOf(AppInfo("com.example.shop", true), AppInfo(pkg, false, state = "paused"))
                val listed = runBlocking { tools.invoke("apps_list", buildJsonObject { }) }
                assertFalse(listed.isError, listed.text)
                val apps = DtaJson.parseToJsonElement(listed.text).jsonObject["result"]!!.jsonObject["apps"]!!.jsonArray
                assertEquals(listOf("com.example.shop" to "running", pkg to "paused"), apps.map { it.jsonObject["packageName"]!!.jsonPrimitive.content to it.jsonObject["state"]!!.jsonPrimitive.content })

                daemon.ops.layoutFailure = io.yamsergey.dta.daemon.adb.AppPausedException(pkg)
                val live = runBlocking { tools.invoke("layout_tree", buildJsonObject { put("app", pkg) }) }
                assertTrue(live.isError, pkg)
                assertTrue(
                    "$pkg is paused by Android in the background (cached). It resumes when the app is opened; network history is still answered from the copy." in live.text,
                    live.text,
                )
                assertFalse("built with DTA" in live.text, live.text)
            }
        }
    }
}
