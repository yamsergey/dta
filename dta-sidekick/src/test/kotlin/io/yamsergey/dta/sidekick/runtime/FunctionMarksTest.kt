package io.yamsergey.dta.sidekick.runtime

import io.yamsergey.dta.protocol.data.PropertyInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test
import kotlin.test.assertEquals

/** D-378: a place that holds a function says so by its kind (type "function", the whole of it no value) in every answer. */
class FunctionMarksTest {
    private class Model {
        val action = MutableStateFlow<() -> Unit>({})
        val arrowText = MutableStateFlow("→ function")
        val onDone: () -> Unit = {}
    }

    private val runtime = Runtime(object : android.content.ContextWrapper(null) {
        override fun getClassLoader(): ClassLoader = FunctionMarksTest::class.java.classLoader!!
    })

    private val whole = listOf(emptyList<String>())

    private fun properties(concise: Boolean): Map<String, PropertyInfo> = runtime.properties(Model(), if (concise) "1" else null, "1").first.associateBy { it.name!! }

    @Test
    fun `a state holder of a function is a function in the listing and in a ViewModel opened`() {
        for (concise in listOf(true, false)) {
            val p = properties(concise)
            assertEquals("function", p.getValue("action").type, "concise $concise")
            assertEquals(whole, p.getValue("action").nonValues, "concise $concise")
            assertEquals("String", p.getValue("arrowText").type)
            assertEquals(null, p.getValue("arrowText").nonValues)
            assertEquals("function", p.getValue("onDone").type)
        }
    }

    @Test
    fun `a function opened by its part is marked whole`() {
        val part = ValueParts.open(Model().action, "1/action", "action", 1, 0, 10, kind = "stateflow")
        assertEquals("function", part.type)
        assertEquals(whole, part.nonValues)
    }
}
