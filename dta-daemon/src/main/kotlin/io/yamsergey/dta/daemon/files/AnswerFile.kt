package io.yamsergey.dta.daemon.files

import io.yamsergey.dta.client.DtaHome
import io.yamsergey.dta.protocol.answers.FileTarget
import io.yamsergey.dta.protocol.rpc.DtaJson
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.io.FilterOutputStream
import java.io.OutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * The one writer of answer files (077 R2; constitution VI): a body, a screen image, an export, a data file or the whole
 * answer of an op with `output`. A path that is given is written as given (an empty one, `--output ''`, counts as none) (008 contracts/mcp.md); without one the file
 * goes to `<home>/answers/<op>-<time>.<ext>`. Written to a temp file next to the target and renamed, so a reader never
 * sees half a file and a failed write leaves the old file. Returns path, size and sha256 of what was written.
 */
class AnswerFile(
    private val defaultDir: () -> File = { File(DtaHome.resolve().root, "answers") },
    private val now: () -> Instant = Instant::now,
) {
    /** The file for [path], or the default one for [op]. */
    fun resolve(path: String?, op: String, ext: String): File =
        if (!path.isNullOrEmpty()) File(path).absoluteFile
        else File(defaultDir(), "$op-${STAMP.format(now())}.$ext").absoluteFile

    fun write(path: String?, op: String, ext: String, bytes: ByteArray, items: Int? = null): FileTarget =
        write(path, op, ext, items) { it.write(bytes) }

    /** Streams [body] into the file; the size and sha256 are those of the bytes it wrote. */
    fun write(path: String?, op: String, ext: String, items: Int? = null, body: (OutputStream) -> Unit): FileTarget {
        val pending = begin(path, op, ext)
        try {
            body(pending.out)
            return pending.commit(items)
        } catch (e: Throwable) {
            pending.abort()
            throw e
        }
    }

    /** A write in progress, for callers that produce the bytes in suspending steps: write to [out], then [commit] or [abort]. */
    class Pending internal constructor(private val target: File, private val temp: File) {
        private val digest = MessageDigest.getInstance("SHA-256")
        private var size = 0L
        private val raw = temp.outputStream().buffered()
        val out: OutputStream = object : FilterOutputStream(raw) {
            override fun write(b: Int) { out.write(b); digest.update(b.toByte()); size++ }
            override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); digest.update(b, off, len); size += len }
            override fun close() { flush() }
        }

        fun commit(items: Int? = null): FileTarget {
            try {
                raw.close()
                try {
                    Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (e: AtomicMoveNotSupportedException) {
                    Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            } finally {
                temp.delete()
            }
            return FileTarget(target.path, size, digest.digest().joinToString("") { "%02x".format(it) }, items)
        }

        /** Drops the temp file; the target is untouched. */
        fun abort() {
            runCatching { raw.close() }
            temp.delete()
        }
    }

    fun begin(path: String?, op: String, ext: String): Pending {
        val target = resolve(path, op, ext)
        val dir = target.parentFile
        try {
            if (path.isNullOrEmpty()) io.yamsergey.dta.daemon.store.OwnerOnlyFiles.mkdirs(dir) else dir?.mkdirs()
        } catch (e: Exception) {
            throw IllegalArgumentException("cannot write $target: ${e.message}", e)
        }
        if (dir != null && !dir.isDirectory) throw IllegalArgumentException("cannot write $target: ${dir.path} is not a folder and cannot be made one")
        return Pending(target, File(dir, ".${target.name}.${System.nanoTime()}.tmp"))
    }

    /**
     * JSON Lines: the first line is [header] (op, device, app, time, statements), then one item per line, so that an
     * agent can stream and filter the file with code. [FileTarget.items] counts the item lines.
     */
    fun writeLines(path: String?, op: String, header: JsonObject, items: Sequence<JsonElement>): FileTarget {
        var count = 0
        val target = write(path, op, "jsonl") { out ->
            fun line(e: JsonElement) { out.write(DtaJson.encodeToString(JsonElement.serializer(), e).toByteArray(Charsets.UTF_8)); out.write('\n'.code) }
            line(header)
            for (item in items) { line(item); count++ }
        }
        return target.copy(items = count)
    }

    private companion object {
        val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmssSSS").withZone(ZoneOffset.UTC)
    }
}
