package androidx.lifecycle

/** Stand-ins named like the androidx classes: the sidekick finds them by class name (it does not link androidx). */
class SavedStateHandle
class SavedStateHandleController(private val h: SavedStateHandle) { fun getHandle() = h }
class SavedStateHandlesVM { val handles = LinkedHashMap<String, SavedStateHandle>() }
