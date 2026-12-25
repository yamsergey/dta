package io.yamsergey.dta.sidecar.ui

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Apps that target Android 16 (API 36) get predictive back: the system no longer calls Activity.onBackPressed(), so Back on an entry closed the
 * sidecar (1.0.2-081SF5 on a phone). The activity registers its own back callback with the window's OnBackInvokedDispatcher (API 33+) and keeps
 * onBackPressed() for older Android; both go through one place.
 */
class BackHandlingTest {
    private val source = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/MainActivity.kt").readText()

    @Test
    fun `the activity registers a back callback with the platform dispatcher`() {
        assertTrue("onBackInvokedDispatcher.registerOnBackInvokedCallback" in source, "MainActivity must register an OnBackInvokedCallback")
    }

    @Test
    fun `the old callback and the new one share one handler`() {
        val handler = Regex("""fun onBackPressed\(\)\s*\{\s*if \(handleBack\(\)\) return""")
        assertTrue(handler.containsMatchIn(source), "onBackPressed() must go through handleBack()")
        assertTrue(Regex("""OnBackInvokedCallback\s*\{\s*if \(!handleBack\(\)\)""").containsMatchIn(source),
            "the OnBackInvokedCallback must go through handleBack()")
    }
}
