package io.yamsergey.dta.sidekick.util

import java.lang.reflect.Type
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * The minSdk is 24; java.util.Base64 (API 26), Type#getTypeName and Application#getProcessName (API 28),
 * Parameter (API 26) crash below that (D-166). These pin the replacements to the old output on the JVM.
 */
class ApiCompatTest {
    private val samples = listOf(
        ByteArray(0), byteArrayOf(0), byteArrayOf(1, 2), byteArrayOf(-1, -2, -3), "hello".toByteArray(),
        ByteArray(255) { it.toByte() }, ByteArray(4096) { (it * 31).toByte() },
    )

    @Test
    fun `base64 encodes exactly like java util basic, no wrapping`() {
        samples.forEach { assertEquals(java.util.Base64.getEncoder().encodeToString(it), Base64Compat.encode(it)) }
        assertEquals(false, Base64Compat.encode(ByteArray(4096)).contains('\n'))
    }

    @Test
    fun `base64 decodes what java util encoded, with and without padding`() {
        samples.forEach { assertContentEquals(it, Base64Compat.decode(java.util.Base64.getEncoder().encodeToString(it))) }
        assertContentEquals("hi".toByteArray(), Base64Compat.decode("aGk"))
    }

    @Test
    fun `base64 refuses what java util refuses`() {
        listOf("a", "!!!!", "aG k=", "aGk=\n", "aGk=aGk=").forEach { bad ->
            val jvm = runCatching { java.util.Base64.getDecoder().decode(bad) }.isFailure
            assertEquals(jvm, runCatching { Base64Compat.decode(bad) }.isFailure, "for '$bad'")
            if (jvm) assertFailsWith<IllegalArgumentException> { Base64Compat.decode(bad) }
        }
    }

    @Suppress("unused")
    class Holder {
        val plain: String = ""
        val list: List<String> = emptyList()
        val map: Map<String, List<Int>> = emptyMap()
        val wild: List<out Number> = emptyList()
        val array: Array<String> = emptyArray()
        val ints: IntArray = IntArray(0)
        val nested: Map.Entry<String, Int>? = null
        val <T> T.ext: Int get() = 0
    }

    @Test
    fun `type names equal Type getTypeName for classes, generics, arrays and nested`() {
        Holder::class.java.declaredFields.forEach { f ->
            assertEquals(f.genericType.typeName, TypeNames.of(f.genericType), f.name)
        }
        listOf<Type>(String::class.java, Int::class.javaPrimitiveType!!, Array<Array<String>>::class.java, Map.Entry::class.java, Holder::class.java)
            .forEach { assertEquals(it.typeName, TypeNames.of(it), it.toString()) }
    }

    @Test
    fun `process name uses the platform from 28 and the command line below`() {
        assertEquals("com.app:svc", ProcessNames.resolve(28, { "com.app:svc" }, { "other" }))
        assertEquals("com.app", ProcessNames.resolve(24, { error("not callable below 28") }, { "com.app\u0000\u0000" }))
        assertEquals("com.app", ProcessNames.resolve(27, { error("x") }, { "com.app" }))
        assertNull(ProcessNames.resolve(24, { error("x") }, { null }))
        assertNull(ProcessNames.resolve(24, { error("x") }, { "" }))
    }

    @Test
    fun `constructor parameter names are unknown below 26 and never invented`() {
        class C(@Suppress("UNUSED_PARAMETER") a: String, @Suppress("UNUSED_PARAMETER") b: Int)
        val ctor = C::class.java.declaredConstructors.single()
        val below = ConstructorParams.of(ctor, 25)
        assertEquals(listOf<String?>(null, null), below.names)
        assertEquals(listOf(String::class.java.name, "int"), below.types.map { TypeNames.of(it) }.takeLast(2))
        // On the JVM the same code at 26+ asks the platform; both answers have one entry per parameter.
        assertEquals(ctor.parameterTypes.size, ConstructorParams.of(ctor, 30).names.size)
    }
}
