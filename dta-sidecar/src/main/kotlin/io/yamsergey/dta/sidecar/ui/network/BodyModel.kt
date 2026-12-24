package io.yamsergey.dta.sidecar.ui.network

import io.yamsergey.dta.present.Units
import io.yamsergey.dta.present.core.proto.ProtoWire
import io.yamsergey.dta.present.network.DataTrees
import io.yamsergey.dta.protocol.network.BodyCodec
import io.yamsergey.dta.protocol.network.BodyInfo
import io.yamsergey.dta.protocol.network.BodyPart
import io.yamsergey.dta.protocol.network.Completeness
import io.yamsergey.dta.sidecar.link.NetworkApi
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import kotlinx.serialization.json.Json

/** What a body is, ready for the screen. [leftOut] bytes were not read yet and [statement] says so and how to read them. */
sealed interface BodyContent {
    val leftOut: Long
    val statement: String? get() = null

    /** [text] as far as it is read; [json]: the whole of it is JSON (Formatted, Tree and Graph apply). */
    data class Text(val text: String, val json: Boolean, val shown: Long, val total: Long, val note: String? = null) : BodyContent {
        override val leftOut: Long get() = total - shown
        override val statement: String? get() = if (leftOut > 0) "${Units.bytes(shown)} of ${Units.bytes(total)} shown; ${Units.bytes(leftOut)} left out. Show more to read on." else null
    }

    data class Image(val bytes: ByteArray, val mime: String) : BodyContent { override val leftOut: Long get() = 0 }

    /** Protobuf by field numbers: [json] is the message with field numbers as keys. */
    data class Protobuf(val json: String, val note: String, val problem: String?) : BodyContent { override val leftOut: Long get() = 0 }

    data class Binary(val hex: String, val total: Long, val note: String?) : BodyContent { override val leftOut: Long get() = 0 }

    data class Missing(val reason: String) : BodyContent { override val leftOut: Long get() = 0 }
}

/**
 * One body, read by `network_body_range` in pages of [pageBytes] (feature 081, FR-012): text shown as far as it is read
 * with the rest counted, images, protobuf by field numbers and binary as a hex head. An encoded body (gzip) is read
 * whole up to [encodedCap] bytes, since a range of compressed bytes says nothing; a larger one is stated, not guessed at.
 */
class BodyModel(
    private val api: NetworkApi,
    private val id: String,
    private val part: BodyPart,
    private val info: BodyInfo,
    private val pageBytes: Int = PAGE,
    private val encodedCap: Long = ENCODED_CAP,
    private val wholeCap: Long = WHOLE_CAP,
) {
    private val read = ByteArrayOutputStream()
    private var total = info.storedBytes
    private var current: BodyContent? = null
    private var failed: String? = null

    /** The first page. */
    fun read(): BodyContent {
        read.reset()
        current = null
        failed = null
        return step()
    }

    /** The next page; the same content when everything is read. */
    fun readMore(): BodyContent = current?.takeIf { it.leftOut <= 0 && read.size().toLong() >= total } ?: step()

    private fun encoded() = info.encoding?.trim()?.lowercase()?.let { it != "identity" && it.isNotEmpty() } == true
    private fun mime() = info.contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
    private fun image() = mime().startsWith("image/")
    private fun protobuf() = mime().let { "protobuf" in it || "grpc" in it }

    private fun step(): BodyContent {
        if (info.storedBytes <= 0 && info.completeness == Completeness.DROPPED) return missing("The app doesn't have this body${info.completenessReason?.let { " ($it)" }.orEmpty()}.")
        // Bodies that need all their bytes: compressed ones, images, protobuf.
        val whole = encoded() || image() || protobuf()
        try {
            val want = if (whole) 0L else read.size() + pageBytes.toLong()
            do {
                val chunk = api.bodyRange(id, part, read.size().toLong(), pageBytes.toLong())
                total = chunk.totalBytes
                read.write(chunk.bytes)
                if (whole && total > (if (encoded()) encodedCap else wholeCap)) {
                    return remember(BodyContent.Missing(
                        (if (encoded()) "The body is ${info.encoding}-compressed and ${Units.bytes(total)}: too large to unpack here." else "The body is ${Units.bytes(total)}: too large to show here.") +
                            " ${Units.bytes(total)} left out. Share it, or read it on your computer."))
                }
                if (chunk.bytes.isEmpty()) break
            } while (read.size() < (if (whole) total else minOf(want, total)))
        } catch (e: Exception) {
            return missing("Couldn't read the body: ${e.message ?: e.javaClass.simpleName}")
        }
        return remember(content())
    }

    private fun remember(c: BodyContent): BodyContent { current = c; return c }

    private fun missing(reason: String): BodyContent = remember(BodyContent.Missing(reason))

    private fun content(): BodyContent {
        var bytes = read.toByteArray()
        var notes = listOfNotNull(gap())
        if (encoded()) {
            val decoded = BodyCodec.decode(bytes, info.encoding)
            if (!decoded.decoded) return BodyContent.Binary(hex(bytes), bytes.size.toLong(), decoded.note)
            bytes = decoded.bytes
        }
        val text = bytes.size.toLong()
        val complete = !encoded() && bytes.size.toLong() < total
        return when {
            image() -> BodyContent.Image(bytes, mime())
            protobuf() -> {
                val framed = if ("grpc" in mime() && bytes.size > 5 && (bytes[0].toInt() == 0 || bytes[0].toInt() == 1)) bytes.copyOfRange(5, bytes.size) else bytes
                val message = ProtoWire.parse(framed)
                BodyContent.Protobuf(Json { prettyPrint = true }.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), ProtoWire.toJson(message)), PROTOBUF_NOTE, message.problem)
            }
            info.binary || BodyCodec.isBinary(info.contentType, bytes.copyOf(minOf(bytes.size, 512))) -> BodyContent.Binary(hex(bytes), if (encoded()) text else total,
                (listOf("Binary, ${Units.bytes(if (encoded()) text else total)}.") + notes).joinToString(" "))
            else -> {
                val shown = utf8Boundary(bytes, complete)
                val string = String(bytes, 0, shown, Charsets.UTF_8)
                val xml = "xml" in mime() && "json" !in mime()
                if (xml) notes = notes + XML_NOTE
                val whole = shown.toLong() >= (if (encoded()) text else total)
                BodyContent.Text(string, json = whole && DataTrees.json(string) != null, shown = shown.toLong(), total = if (encoded()) text else total, note = notes.joinToString(" · ").ifEmpty { null })
            }
        }
    }

    /** Why the app's copy is not the whole body, in its words; null when it is whole (or only not read by the app). */
    private fun gap(): String? = if (info.completeness.isGap) "The body is ${info.completeness.name.lowercase().replace('_', ' ')}${info.completenessReason?.let { " ($it)" }.orEmpty()}." else null

    /** The end of the last whole character in [bytes]: a page can end inside one. */
    private fun utf8Boundary(bytes: ByteArray, cut: Boolean): Int {
        if (!cut) return bytes.size
        var end = bytes.size
        var back = 0
        while (back < 4 && end > 0) {
            val ok = runCatching {
                Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes, 0, end))
            }.isSuccess
            if (ok) return end
            end--; back++
        }
        return bytes.size
    }

    private fun hex(bytes: ByteArray): String {
        val head = bytes.copyOf(minOf(bytes.size, HEX_HEAD))
        return head.toList().chunked(16).withIndex().joinToString("\n") { (line, row) -> "%04x  ".format(line * 16) + row.joinToString(" ") { "%02x".format(it) } }
    }

    companion object {
        const val PAGE = 128 * 1024
        const val ENCODED_CAP = 2L * 1024 * 1024
        const val WHOLE_CAP = 8L * 1024 * 1024
        const val HEX_HEAD = 256
        const val PROTOBUF_NOTE = "Fields by number. Field names need schemas: use DTA on your computer."
        const val XML_NOTE = "XML tree on your computer"
    }
}
