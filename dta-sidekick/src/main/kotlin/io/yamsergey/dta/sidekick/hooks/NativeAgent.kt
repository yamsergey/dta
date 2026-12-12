package io.yamsergey.dta.sidekick.hooks

/** JNI surface of libdta-agent.so (src/main/cpp/agent.cc). Callable only after [HookAttach]. */
internal object NativeAgent {
    @JvmStatic external fun nativeIsAttached(): Boolean

    /** Why the agent's last attach failed (the runtime's own words); null when it did not. */
    @JvmStatic external fun nativeAttachError(): String?

    /** @return null on success, otherwise the reason. */
    @JvmStatic external fun nativeAddToBootstrap(jarPath: String): String?

    /** [nativeMethodState] results (feature 019). */
    const val PRESENT = 0
    const val ABSENT = 1
    const val ABSTRACT = 2
    const val NATIVE = 3
    const val UNKNOWN = 4

    /** Whether [target] declares [method][descriptor] in a hookable form; never reloads the class. */
    @JvmStatic external fun nativeMethodState(target: Class<*>, method: String, descriptor: String): Int

    const val ENTRY = 0
    const val EXIT = 1
    const val CONTROL = 2

    /**
     * Installs one hook ([ENTRY], [EXIT] or [CONTROL]) on an already-loaded class by
     * retransforming it.
     * @return null on success, otherwise "<transform reason>\u001f<runtime detail>" (the class
     * keeps its previous form); see [Hooks.refused].
     */
    @JvmStatic external fun nativeHook(target: Class<*>, method: String, descriptor: String, kind: Int): String?

    /**
     * Feature 064: takes one hook ([ENTRY], [EXIT] or [CONTROL]) out of [target]'s code by
     * retransforming it with the class's remaining hooks; the original code when none remain.
     * @return null on success, otherwise the reason (the hook is then still in the code).
     */
    /** Several hooks on one class in one class reload; same contract as [nativeHook] for all of them. */
    @JvmStatic external fun nativeHookMany(target: Class<*>, methods: Array<String>, descriptors: Array<String>, kinds: IntArray): String?

    @JvmStatic external fun nativeUnhook(target: Class<*>, method: String, descriptor: String, kind: Int): String?

    /**
     * Feature 027: the live instances of [target] and its subclasses (interfaces included);
     * null when the runtime refused (the agent logs why).
     */
    @JvmStatic external fun nativeInstances(target: Class<*>): Array<Any?>?

    /**
     * Feature 074: one whole-heap walk summing objects and shallow bytes per class, aborting itself past
     * [maxPauseMs]. Returns `[Class[] classes, long[] counts, long[] bytes, long[] {pauseMicros, objects,
     * untagged, stopped}, String error]`; classes/counts/bytes are null when the walk stopped or failed;
     * null when the agent is not attached.
     */
    @JvmStatic external fun nativeHeapHistogram(maxPauseMs: Long): Array<Any?>?

    /**
     * Feature 074: the live instances of exactly [target] (077: and of its subclasses when [subclasses]), each with a
     * persistent id (JVMTI tag, kept while the object lives): `[id, shallowBytes, id, shallowBytes, …]`; null when the
     * runtime refused.
     */
    @JvmStatic external fun nativeHeapInstanceIds(target: Class<*>, subclasses: Boolean): LongArray?

    /** Feature 077: the persistent id of each object (one it has none of is tagged now); null when the agent is not attached. */
    @JvmStatic external fun nativeHeapIdsOf(objects: Array<Any?>): LongArray?

    /** Feature 077: the number in the upper bits of every id this process gives; an id of another process has another one. */
    @JvmStatic external fun nativeHeapEpoch(): Long

    /** Feature 074: the objects behind [ids], aligned with them; null entries where the object is gone. */
    @JvmStatic external fun nativeHeapObjects(ids: LongArray): Array<Any?>?
}
