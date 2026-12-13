package io.yamsergey.dta.sidekick.runtime

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.SavedStateHandleController
import androidx.lifecycle.SavedStateHandlesVM
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertSame

/** D-213: a ViewModel that took the SavedStateHandle only as a constructor parameter still has its saved state found. */
class SavedStateLookupTest {
    private class ParamOnly(@Suppress("UNUSED_PARAMETER") handle: SavedStateHandle) // no field, like SessionViewModel
    private class WithTag(val tags: Map<String, Any>)

    @Test
    fun `a handle kept in the store's SavedStateHandlesVM under the ViewModel's key is found`() {
        val h = SavedStateHandle()
        val vm = ParamOnly(h)
        val handlesVm = SavedStateHandlesVM().apply { handles["vm-19"] = h; handles["vm-01"] = SavedStateHandle() }
        assertSame(h, SavedStateLookup.find(vm, null, "vm-19", listOf(vm, handlesVm)))
    }

    @Test
    fun `a handle behind a SavedStateHandleController in the ViewModel's tags is found`() {
        val h = SavedStateHandle()
        assertSame(h, SavedStateLookup.find(WithTag(mapOf("tag" to SavedStateHandleController(h))), null, null, emptyList()))
    }

    @Test
    fun `a handle held in a field wins, and no handle anywhere is null`() {
        val h = SavedStateHandle()
        assertSame(h, SavedStateLookup.find(Any(), h, null, emptyList()))
        assertNull(SavedStateLookup.find(ParamOnly(SavedStateHandle()), null, "vm-19", emptyList()))
    }
}
