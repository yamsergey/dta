package io.yamsergey.dta.present.core.proto

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

/** The four wire types a message can hold; groups (3, 4) are not read. */
enum class WireType { VARINT, FIXED64, LENGTH_DELIMITED, FIXED32 }

/**
 * One field as the wire says it: its [number] and [type] and the value for that type. Without a schema the
 * wire cannot tell a string from bytes from a nested message, so a length-delimited value is [text] when it is
 * printable UTF-8, else [nested] when all of it parses as a message ([guessed]), else raw [bytes].
 */
class WireField(
    val number: Int,
    val type: WireType,
    /** VARINT: the 64-bit value as read (negative when bit 63 is set). */
    val varint: Long = 0,
    /** FIXED32 (unsigned, in a Long) and FIXED64 (as read): the little-endian value. */
    val fixed: Long = 0,
    val bytes: ByteArray? = null,
    val text: String? = null,
    val nested: WireMessage? = null,
) {
    val guessed: Boolean get() = nested != null

    /** The varint as an unsigned decimal. */
    val unsigned: String get() = java.lang.Long.toUnsignedString(varint)

    /** The varint read as `sint32`/`sint64`. */
    val zigzag: Long get() = (varint ushr 1) xor -(varint and 1)

    val float: Float get() = java.lang.Float.intBitsToFloat(fixed.toInt())
    val double: Double get() = java.lang.Double.longBitsToDouble(fixed)
}

/** The fields read, in order; [problem] says why reading stopped early (everything before it is kept). */
class WireMessage(val fields: List<WireField>, val problem: String?)

/**
 * Protobuf without a schema (feature 081): fields by number. What the sidecar shows on the phone, where no
 * schema is at hand; the view says so ([NOTE]) and states a body it could not read to the end.
 */
object ProtoWire {
    const val NOTE = "Protobuf shown by field numbers: no schema is applied, so strings, nested messages and numbers are guesses from the wire."

    private const val MAX_DEPTH = 16

    fun parse(bytes: ByteArray): WireMessage = parse(bytes, 0, bytes.size, 0, 0)

    private fun parse(b: ByteArray, from: Int, to: Int, base: Int, depth: Int): WireMessage {
        val fields = ArrayList<WireField>()
        var i = from
        fun stop(why: String) = WireMessage(fields, "$why at byte ${i - from + base}")
        while (i < to) {
            val start = i
            val tag = readVarint(b, i, to) ?: return stop("truncated or over-long field key")
            i += tag.second
            val number = tag.first ushr 3
            if (number == 0L || number > 536_870_911L) { i = start; return stop("field number $number is not valid") }
            when (val wire = (tag.first and 7).toInt()) {
                0 -> {
                    val v = readVarint(b, i, to) ?: run { return stop("field $number: truncated or over-long varint") }
                    i += v.second
                    fields += WireField(number.toInt(), WireType.VARINT, varint = v.first)
                }
                1 -> {
                    if (to - i < 8) return stop("field $number: fixed64 needs 8 bytes, ${to - i} left")
                    fields += WireField(number.toInt(), WireType.FIXED64, fixed = le(b, i, 8)); i += 8
                }
                5 -> {
                    if (to - i < 4) return stop("field $number: fixed32 needs 4 bytes, ${to - i} left")
                    fields += WireField(number.toInt(), WireType.FIXED32, fixed = le(b, i, 4)); i += 4
                }
                2 -> {
                    val len = readVarint(b, i, to) ?: run { return stop("field $number: truncated length") }
                    i += len.second
                    val n = len.first
                    if (n < 0 || n > to - i) return stop("field $number: needs $n bytes, ${to - i} left")
                    val size = n.toInt()
                    fields += lengthDelimited(number.toInt(), b, i, size, base + (i - from), depth)
                    i += size
                }
                else -> { i = start; return stop("field $number: wire type $wire is not read" + if (wire == 3 || wire == 4) " (groups)" else "") }
            }
        }
        return WireMessage(fields, null)
    }

    private fun lengthDelimited(number: Int, b: ByteArray, at: Int, size: Int, base: Int, depth: Int): WireField {
        val content = b.copyOfRange(at, at + size)
        printable(content)?.let { return WireField(number, WireType.LENGTH_DELIMITED, bytes = content, text = it) }
        if (size > 0 && depth < MAX_DEPTH) {
            val inner = parse(b, at, at + size, base, depth + 1)
            if (inner.problem == null && inner.fields.isNotEmpty()) return WireField(number, WireType.LENGTH_DELIMITED, bytes = content, nested = inner)
        }
        return WireField(number, WireType.LENGTH_DELIMITED, bytes = content)
    }

    /** The bytes as text when they are valid UTF-8 without control characters (newline, return and tab allowed); empty is empty text. */
    private fun printable(content: ByteArray): String? {
        val text = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(content)).let(CharBuffer::toString)
        } catch (_: java.nio.charset.CharacterCodingException) {
            return null
        }
        return text.takeIf { t -> t.none { it.isISOControl() && it != '\n' && it != '\r' && it != '\t' } }
    }

    private fun le(b: ByteArray, at: Int, n: Int): Long {
        var v = 0L
        for (k in n - 1 downTo 0) v = (v shl 8) or (b[at + k].toLong() and 0xff)
        return v
    }

    /** (value, bytes used), or null when the varint is cut off or longer than 10 bytes. */
    private fun readVarint(b: ByteArray, at: Int, to: Int): Pair<Long, Int>? {
        var v = 0L
        var shift = 0
        var i = at
        while (i < to && shift < 70) {
            val x = b[i].toInt() and 0xff
            if (shift < 64) v = v or ((x and 0x7f).toLong() shl shift)
            i++
            if (x and 0x80 == 0) return v to (i - at)
            shift += 7
        }
        return null
    }

    /** The message as JSON: keys are field numbers, a repeated number is an array, a nested guess is an object, `_problem` says why reading stopped. */
    fun toJson(message: WireMessage): JsonObject {
        val grouped = LinkedHashMap<String, MutableList<JsonElement>>()
        message.fields.forEach { grouped.getOrPut(it.number.toString()) { ArrayList() } += value(it) }
        val out = LinkedHashMap<String, JsonElement>()
        grouped.forEach { (k, v) -> out[k] = if (v.size == 1) v[0] else JsonArray(v) }
        message.problem?.let { out["_problem"] = JsonPrimitive(it) }
        return JsonObject(out)
    }

    private fun value(f: WireField): JsonElement = when (f.type) {
        WireType.VARINT -> if (f.varint >= 0) JsonPrimitive(f.varint) else JsonPrimitive(f.unsigned)
        WireType.FIXED32 -> JsonPrimitive(f.fixed)
        WireType.FIXED64 -> if (f.fixed >= 0) JsonPrimitive(f.fixed) else JsonPrimitive(java.lang.Long.toUnsignedString(f.fixed))
        WireType.LENGTH_DELIMITED -> when {
            f.text != null -> JsonPrimitive(f.text)
            f.nested != null -> toJson(f.nested)
            else -> JsonPrimitive("bytes(${f.bytes!!.size}) " + f.bytes.joinToString(" ") { "%02x".format(it) })
        }
    }
}
