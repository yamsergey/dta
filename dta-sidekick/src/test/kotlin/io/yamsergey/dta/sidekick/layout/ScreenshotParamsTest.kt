package io.yamsergey.dta.sidekick.layout

import io.yamsergey.dta.protocol.layout.DegradationCodes
import io.yamsergey.dta.protocol.layout.LayoutTreeParams
import io.yamsergey.dta.protocol.layout.ScreenImageState
import io.yamsergey.dta.protocol.rpc.DtaJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Feature 081 (A9): `layout_tree` with `screenshot` - the param, and when the app cannot take the picture (the tree is still returned). */
class ScreenshotParamsTest {
    @Test
    fun `screenshot is off by default and parsed when given`() {
        assertFalse(LayoutTreeParams.parse(null).screenshot)
        assertFalse(LayoutTreeParams.parse(JsonObject(emptyMap())).screenshot)
        assertTrue(LayoutTreeParams.parse(JsonObject(mapOf("screenshot" to JsonPrimitive(true)))).screenshot)
        assertTrue(LayoutTreeParams(screenshot = true).toJson()["screenshot"].toString() == "true")
    }

    @Test
    fun `a malformed screenshot param is an invalid-params error`() {
        val failure = runCatching { LayoutTreeParams.parse(JsonObject(mapOf("screenshot" to JsonPrimitive("yes please")))) }.exceptionOrNull()
        assertTrue(failure is io.yamsergey.dta.protocol.rpc.InvalidParamsException, "$failure")
    }

    private fun root(title: String = "Main", secure: Boolean = false, base: Boolean = true) = ScreenshotPlan.RootInfo(title, secure, base)

    @Test
    fun `below API 26 the picture is not taken and the reason names the API`() {
        val refused = assertIs<ScreenshotPlan.Refused>(ScreenshotPlan.decide(25, listOf(root())))
        assertEquals(ScreenImageState.NOT_TAKEN, refused.state)
        assertEquals(DegradationCodes.SCREEN_NOT_TAKEN, refused.code)
        assertTrue("API 26" in refused.reason && "25" in refused.reason, refused.reason)
    }

    @Test
    fun `no visible window is not taken, with the reason`() {
        val refused = assertIs<ScreenshotPlan.Refused>(ScreenshotPlan.decide(34, emptyList()))
        assertEquals(ScreenImageState.NOT_TAKEN, refused.state)
        assertTrue("no visible window" in refused.reason, refused.reason)
    }

    @Test
    fun `windows but none of an activity is not taken`() {
        val refused = assertIs<ScreenshotPlan.Refused>(ScreenshotPlan.decide(34, listOf(root("Popup", base = false))))
        assertEquals(ScreenImageState.NOT_TAKEN, refused.state)
        assertTrue("activity" in refused.reason, refused.reason)
    }

    @Test
    fun `a secure window is blocked and named`() {
        val refused = assertIs<ScreenshotPlan.Refused>(ScreenshotPlan.decide(34, listOf(root(), root("Pay", secure = true, base = false))))
        assertEquals(ScreenImageState.BLOCKED, refused.state)
        assertEquals(DegradationCodes.SCREEN_BLOCKED, refused.code)
        assertTrue("Pay" in refused.reason, refused.reason)
    }

    @Test
    fun `the activity window is taken, the other windows are named as not in the picture`() {
        val take = assertIs<ScreenshotPlan.Take>(ScreenshotPlan.decide(26, listOf(root("Main"), root("Dialog", base = false), root("Menu", base = false))))
        assertEquals(0, take.baseIndex)
        assertEquals(listOf("Dialog", "Menu"), take.missing)
        val alone = assertIs<ScreenshotPlan.Take>(ScreenshotPlan.decide(34, listOf(root())))
        assertEquals(emptyList(), alone.missing)
    }

    @Test
    fun `a refused picture still leaves the tree to the caller - the statement is a marker plus a screen image`() {
        val refused = assertIs<ScreenshotPlan.Refused>(ScreenshotPlan.decide(24, listOf(root())))
        val image = refused.image()
        assertEquals(ScreenImageState.NOT_TAKEN, image.state)
        assertEquals(refused.reason, image.reason)
        assertEquals(null, image.data)
        assertEquals(DegradationCodes.SCREEN_NOT_TAKEN, refused.marker().reason.substringBefore(':'))
        assertTrue(DtaJson.encodeToString(io.yamsergey.dta.protocol.layout.ScreenImage.serializer(), image).contains("not-taken"))
    }
}
