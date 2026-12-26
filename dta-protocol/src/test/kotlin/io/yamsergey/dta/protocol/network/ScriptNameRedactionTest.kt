package io.yamsergey.dta.protocol.network

import kotlin.test.Test
import kotlin.test.assertFalse

/** A script's name is shown wherever the script is mentioned on an entry, so a secret in it is masked like any other. */
class ScriptNameRedactionTest {
    @Test
    fun `an entry's script name is masked for agents`() {
        val entry = HttpEntry("a", "r", 0, "okhttp3", null, "GET", "http://h/x", HttpState.COMPLETE,
            interventions = listOf(InterventionRecord("s1", scriptName = "Delay · /echo?api_key=SEED-QUERY-123")))
        val shown = Redactor.entry(entry).first as HttpEntry
        assertFalse("SEED-QUERY-123" in shown.interventions.single().scriptName!!, shown.interventions.single().scriptName)
    }

    @Test
    fun `an encoded secret in a rule's name has the fingerprint of the entry's URL`() {
        val url = "http://h/echo?api_key=SEED%2BQUERY-123"
        val entry = HttpEntry("a", "r", 0, "okhttp3", null, "GET", url, HttpState.COMPLETE,
            interventions = listOf(InterventionRecord("s1", scriptName = "Delay 1 s · /echo?api_key=SEED%2BQUERY-123", rule = true)))
        val shown = Redactor.entry(entry).first as HttpEntry
        kotlin.test.assertEquals("Delay 1 s · " + shown.url.removePrefix("http://h"), shown.interventions.single().scriptName)
    }
}
