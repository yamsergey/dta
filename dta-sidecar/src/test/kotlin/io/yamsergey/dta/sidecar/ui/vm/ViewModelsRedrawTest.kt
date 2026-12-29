package io.yamsergey.dta.sidecar.ui.vm

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** D-400: the ViewModels list was built anew with every status the link said again. */
class ViewModelsRedrawTest {
    @Test
    fun `reading a list that says the same changes nothing on screen`() {
        val api = FakeRuntimeApi().also { it.list = io.yamsergey.dta.protocol.data.ViewModelList(listOf(FakeRuntimeApi.vm("v1", "com.example.CatalogViewModel", "Main"))) }
        val model = ViewModelListModel(api, "Weather")
        model.load()
        val first = model.state.shape
        model.load()
        assertEquals(first, model.state.shape)
        val screen = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/vm/ViewModelsScreen.kt").readText()
        assertTrue("redraw.of(" in screen && ".shape" in screen && "layOutNow()" in screen)
    }
}
