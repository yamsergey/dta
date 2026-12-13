package io.yamsergey.dta.sidekick.runtime

import io.yamsergey.dta.sidekick.data.Reflect
import java.lang.reflect.Modifier

internal object SavedStateLookup {
    const val HANDLE = "androidx.lifecycle.SavedStateHandle"


    /**
     * D-213: the ViewModel's SavedStateHandle. A handle held in a field is the ViewModel's own; one that only went through the
     * constructor (`class VM(handle: SavedStateHandle)`) lives where the framework put it: the ViewModel's own tags and closeables
     * (a SavedStateHandleController) or the store's SavedStateHandlesVM, which keeps the handle by the ViewModel's key.
     */
    fun find(vm: Any, fieldHandle: Any?, key: String?, siblings: Collection<Any?>): Any? {
        if (fieldHandle != null) return fieldHandle
        fun asHandle(o: Any?): Any? = when {
            o == null -> null
            Values.isA(o.javaClass, HANDLE) -> o
            Values.isA(o.javaClass, "androidx.lifecycle.SavedStateHandleController") ->
                runCatching { Reflect.call(o, "getHandle") }.getOrNull()?.takeIf { Values.isA(it.javaClass, HANDLE) }
            else -> null
        }
        fun inside(o: Any?): Any? = when (o) {
            is Map<*, *> -> o.values.firstNotNullOfOrNull { asHandle(it) }
            is Collection<*> -> o.firstNotNullOfOrNull { asHandle(it) }
            else -> asHandle(o)
        }
        // The ViewModel's own bag of tags / closeables (also inside the 2.9 ViewModelImpl).
        val own = generateSequence(vm.javaClass as Class<*>) { it.superclass }.takeWhile { it != Any::class.java }
            .flatMap { it.declaredFields.asSequence() }.filter { !Modifier.isStatic(it.modifiers) }
            .mapNotNull { f -> runCatching { f.isAccessible = true; f.get(vm) }.getOrNull() }.toList()
        for (o in own) {
            inside(o)?.let { return it }
            if (o.javaClass.name.startsWith("androidx.lifecycle.")) {
                Reflect.fields(o.javaClass).forEach { f -> runCatching { f.isAccessible = true; inside(f.get(o)) }.getOrNull()?.let { return it } }
            }
        }
        if (key != null) for (sib in siblings) {
            if (sib != null && Values.isA(sib.javaClass, "androidx.lifecycle.SavedStateHandlesVM")) {
                val handles = runCatching { Reflect.field(sib, "handles") as? Map<*, *> }.getOrNull()
                asHandle(handles?.get(key))?.let { return it }
            }
        }
        return null
    }
}
