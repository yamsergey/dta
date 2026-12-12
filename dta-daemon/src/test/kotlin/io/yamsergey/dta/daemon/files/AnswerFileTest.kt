package io.yamsergey.dta.daemon.files

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** 077 A1 (research R2): the one file writer. */
class AnswerFileTest {
    private val home = Files.createTempDirectory("answer-file").toFile()
    private val answers = File(home, "answers")
    private val writer = AnswerFile({ answers }, { Instant.parse("2026-12-12T10:11:12.345Z") })

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun `a given path is written as given, with size and sha256`() {
        val target = File(home, "out/body.bin")
        val bytes = byteArrayOf(1, 2, 3, 4)
        val t = writer.write(target.path, "network.body", "bin", bytes)
        assertEquals(target.absolutePath, t.path)
        assertEquals(4L, t.sizeBytes)
        assertEquals(sha(bytes), t.sha256)
        assertTrue(bytes.contentEquals(target.readBytes()))
        assertTrue(!answers.exists(), "a given path never touches the default folder")
    }

    @Test
    fun `no path writes under answers as op and time`() {
        val t = writer.write(null, "timeline.events", "jsonl", "x".toByteArray())
        assertEquals(File(answers, "timeline.events-20261212-101112345.jsonl").absolutePath, t.path)
        assertTrue(File(t.path).isFile)
    }

    @Test
    fun `an empty path counts as none`() {
        val t = writer.write("", "timeline.events", "jsonl", "x".toByteArray())
        assertEquals(File(answers, "timeline.events-20261212-101112345.jsonl").absolutePath, t.path)
    }

    @Test
    fun `the write is atomic - no temp file is left and an existing file is replaced whole`() {
        val target = File(home, "a.txt").apply { writeText("old old old old") }
        writer.write(target.path, "x", "txt", "new".toByteArray())
        assertEquals("new", target.readText())
        assertEquals(listOf("a.txt"), home.list()!!.filter { it.startsWith("a") || it.contains("tmp") })
    }

    @Test
    fun `a failing stream leaves the old file and no temp file`() {
        val target = File(home, "keep.txt").apply { writeText("keep") }
        assertFailsWith<IllegalStateException> {
            writer.write(target.path, "x", "txt") { out -> out.write("par".toByteArray()); error("boom") }
        }
        assertEquals("keep", target.readText())
        assertEquals(listOf("keep.txt"), home.list()!!.filter { it.startsWith("keep") || it.endsWith(".tmp") })
    }

    @Test
    fun `a stream is hashed and counted as written`() {
        val t = writer.write(File(home, "s.txt").path, "x", "txt") { out -> out.write("ab".toByteArray()); out.write("cd".toByteArray()) }
        assertEquals(4L, t.sizeBytes)
        assertEquals(sha("abcd".toByteArray()), t.sha256)
    }

    @Test
    fun `json lines hold a header line then one item per line, and items counts them`() {
        val header = JsonObject(mapOf("op" to JsonPrimitive("timeline.events"), "statements" to JsonPrimitive("none")))
        val items = (1..3).map { JsonObject(mapOf("n" to JsonPrimitive(it))) }
        val t = writer.writeLines(File(home, "events.jsonl").path, "timeline.events", header, items.asSequence())
        assertEquals(3, t.items)
        val lines = File(t.path).readLines()
        assertEquals(4, lines.size)
        assertEquals("timeline.events", Json.parseToJsonElement(lines[0]).jsonObject["op"]!!.jsonPrimitive.content)
        assertEquals(listOf("1", "2", "3"), lines.drop(1).map { Json.parseToJsonElement(it).jsonObject["n"]!!.jsonPrimitive.content })
        assertEquals(sha(File(t.path).readBytes()), t.sha256)
        assertEquals(File(t.path).length(), t.sizeBytes)
    }

    @Test
    fun `json lines without a path go under answers with the jsonl extension`() {
        val t = writer.writeLines(null, "network.list", JsonObject(emptyMap()), emptySequence())
        assertTrue(t.path.endsWith("network.list-20261212-101112345.jsonl"), t.path)
        assertEquals(0, t.items)
    }

    @Test
    fun `an unwritable path says which path and why`() {
        val blocker = File(home, "file").apply { writeText("x") }
        val e = assertFailsWith<IllegalArgumentException> { writer.write(File(blocker, "sub/out.txt").path, "x", "txt", ByteArray(1)) }
        assertTrue(blocker.path in e.message!!, e.message)
    }
}
