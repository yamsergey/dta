package io.yamsergey.dta.sidekick.util

import android.os.Build
import java.lang.reflect.Constructor
import java.lang.reflect.GenericArrayType
import java.lang.reflect.Type

/*
 * Replacements for platform calls newer than the sidekick's minSdk (24). Each is plain JVM code, so a unit
 * test pins it to what the newer call answered (D-166).
 */

/** Standard Base64 without line breaks: what `java.util.Base64` (API 26) answers, usable from API 24. */
internal object Base64Compat {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private val REVERSE = IntArray(128) { -1 }.also { t -> ALPHABET.forEachIndexed { i, c -> t[c.code] = i } }

    fun encode(bytes: ByteArray): String {
        val out = StringBuilder((bytes.size + 2) / 3 * 4)
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xff
            val b1 = if (i + 1 < bytes.size) bytes[i + 1].toInt() and 0xff else -1
            val b2 = if (i + 2 < bytes.size) bytes[i + 2].toInt() and 0xff else -1
            out.append(ALPHABET[b0 shr 2])
            out.append(ALPHABET[(b0 and 3 shl 4) or (if (b1 < 0) 0 else b1 shr 4)])
            out.append(if (b1 < 0) '=' else ALPHABET[(b1 and 15 shl 2) or (if (b2 < 0) 0 else b2 shr 6)])
            out.append(if (b2 < 0) '=' else ALPHABET[b2 and 63])
            i += 3
        }
        return out.toString()
    }

    /** Strict like `java.util.Base64.getDecoder()`: no whitespace, padding optional but only at the end. */
    fun decode(text: String): ByteArray {
        var end = text.length
        var pad = 0
        while (end > 0 && text[end - 1] == '=') { end--; pad++ }
        require(pad <= 2) { "Input byte array has wrong 4-byte ending unit" }
        val bits = IntArray(end)
        for (i in 0 until end) {
            val c = text[i].code
            val v = if (c < 128) REVERSE[c] else -1
            require(v >= 0) { "Illegal base64 character ${Integer.toHexString(c)}" }
            bits[i] = v
        }
        val rem = end % 4
        require(rem != 1) { "Last unit does not have enough valid bits" }
        require(pad == 0 || (end + pad) % 4 == 0) { "Input byte array has wrong 4-byte ending unit" }
        val out = java.io.ByteArrayOutputStream(end * 3 / 4)
        var i = 0
        while (i + 4 <= end) {
            val n = bits[i] shl 18 or (bits[i + 1] shl 12) or (bits[i + 2] shl 6) or bits[i + 3]
            out.write(n shr 16); out.write(n shr 8); out.write(n)
            i += 4
        }
        if (rem == 2) out.write((bits[i] shl 2) or (bits[i + 1] shr 4))
        if (rem == 3) { out.write((bits[i] shl 2) or (bits[i + 1] shr 4)); out.write((bits[i + 1] shl 4) or (bits[i + 2] shr 2)) }
        return out.toByteArray()
    }
}

/** `Type#getTypeName` (API 28) for API 24: class names with `[]` for arrays, generics as `Type#toString` prints them. */
internal object TypeNames {
    fun of(type: Type): String = when (type) {
        is Class<*> -> if (type.isArray) of(type.componentType!!) + "[]" else type.name
        is GenericArrayType -> of(type.genericComponentType) + "[]"
        else -> type.toString()
    }
}

internal object ProcessNames {
    /** The process name: the platform's from API 28, else the first entry of /proc/self/cmdline; null when neither answers. */
    fun resolve(sdk: Int, modern: () -> String?, cmdline: () -> String?): String? {
        if (sdk >= 28) return modern()
        return cmdline()?.substringBefore('\u0000')?.trim()?.ifEmpty { null }
    }

    fun current(): String? = resolve(
        Build.VERSION.SDK_INT,
        { @Suppress("NewApi") android.app.Application.getProcessName() },
        { runCatching { java.io.File("/proc/self/cmdline").readText() }.getOrNull() },
    )
}

/** A constructor's parameter types and, where the platform has them (API 26+, compiled with names), their names. */
internal class ConstructorParams(val types: List<Type>, val names: List<String?>) {
    companion object {
        fun of(ctor: Constructor<*>, sdk: Int = Build.VERSION.SDK_INT): ConstructorParams {
            val generic = ctor.genericParameterTypes
            val raw = ctor.parameterTypes
            // The generic list can be shorter (synthetic/outer parameters): then the raw types are the truth.
            val types: List<Type> = if (generic.size == raw.size) generic.toList() else raw.toList()
            val names: List<String?> = if (sdk >= 26) namesFromPlatform(ctor, raw.size) else List(raw.size) { null }
            return ConstructorParams(types, names)
        }

        @android.annotation.SuppressLint("NewApi") // called only when sdk >= 26
        private fun namesFromPlatform(ctor: Constructor<*>, count: Int): List<String?> {
            val ps = ctor.parameters
            return List(count) { i -> ps.getOrNull(i)?.takeIf { it.isNamePresent }?.name }
        }
    }
}
