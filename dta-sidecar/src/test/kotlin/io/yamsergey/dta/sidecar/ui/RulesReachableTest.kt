package io.yamsergey.dta.sidecar.ui

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/** Rules is reached from Network also with no rule on (feature 081): the bar above the list shows only while one is. */
class RulesReachableTest {
    @Test
    fun `the Network top bar has Rules beside Settings`() {
        val activity = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/MainActivity.kt").readText()
        val network = activity.substringAfter("if (s == Section.NETWORK) {").substringBefore("} else if (s == Section.DATA)")
        assertTrue("dta_sidecar_ic_schedule, \"Rules\"" in network && "openRules()" in network, network)
        assertTrue("dta_sidecar_ic_settings, \"Settings\"" in network, network)
    }
}
