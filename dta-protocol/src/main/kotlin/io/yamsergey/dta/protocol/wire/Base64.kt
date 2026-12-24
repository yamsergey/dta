package io.yamsergey.dta.protocol.wire

/**
 * Standard Base64 (RFC 4648 §4, with padding), our own: `java.util.Base64` needs Android API 26 and the
 * wire halves run on API 24. Both the server and the client half use it.
 */
object Base64 {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private val REVERSE = IntArray(128) { -1 }.also { table -> ALPHABET.forEachIndexed { i, c -> table[c.code] = i } }

    fun encode(bytes: ByteArray): String {
        val out = StringBuilder((bytes.size + 2) / 3 * 4)
        var i = 0
        while (i + 2 < bytes.size) {
            val n = ((bytes[i].toInt() and 0xFF) shl 16) or ((bytes[i + 1].toInt() and 0xFF) shl 8) or (bytes[i + 2].toInt() and 0xFF)
            out.append(ALPHABET[n shr 18 and 63]).append(ALPHABET[n shr 12 and 63]).append(ALPHABET[n shr 6 and 63]).append(ALPHABET[n and 63])
            i += 3
        }
        when (bytes.size - i) {
            1 -> {
                val n = (bytes[i].toInt() and 0xFF) shl 16
                out.append(ALPHABET[n shr 18 and 63]).append(ALPHABET[n shr 12 and 63]).append("==")
            }
            2 -> {
                val n = ((bytes[i].toInt() and 0xFF) shl 16) or ((bytes[i + 1].toInt() and 0xFF) shl 8)
                out.append(ALPHABET[n shr 18 and 63]).append(ALPHABET[n shr 12 and 63]).append(ALPHABET[n shr 6 and 63]).append('=')
            }
        }
        return out.toString()
    }

    /** Decodes padded Base64; anything outside the alphabet or a wrong length is an [IllegalArgumentException]. */
    fun decode(text: String): ByteArray {
        require(text.length % 4 == 0) { "Base64 length ${text.length} is not a multiple of 4" }
        if (text.isEmpty()) return ByteArray(0)
        val pad = when {
            text.endsWith("==") -> 2
            text.endsWith("=") -> 1
            else -> 0
        }
        val out = ByteArray(text.length / 4 * 3 - pad)
        var o = 0
        var i = 0
        while (i < text.length) {
            var n = 0
            var count = 0
            for (j in 0 until 4) {
                val c = text[i + j]
                val v = if (c == '=' && i + j >= text.length - pad) 0 else {
                    require(c.code < 128 && REVERSE[c.code] >= 0) { "Illegal Base64 character '$c' at ${i + j}" }
                    REVERSE[c.code]
                }
                n = (n shl 6) or v
                count++
            }
            if (o < out.size) out[o++] = (n shr 16).toByte()
            if (o < out.size) out[o++] = (n shr 8).toByte()
            if (o < out.size) out[o++] = n.toByte()
            i += 4
        }
        return out
    }
}
