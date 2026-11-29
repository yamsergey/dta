package io.yamsergey.dta.sidekick.nativelib

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * D-174: every native library the sidekick AAR packages must load on a 16 KB page device (Android 15+).
 * The platform refuses a library (and shows the "Android App Compatibility" dialog for the app) when
 * a LOAD segment is aligned below 16 KB or when the GNU_RELRO range does not end on a 16 KB boundary
 * ("RELRO alignment check failed"). The directories come from the build (mergeDebug/ReleaseNativeLibs).
 */
class NativeLibAlignmentTest {

    private val page = 16384L

    data class Problem(val lib: String, val what: String)

    private fun libDirs(): List<File> =
        System.getProperty("dta.nativeLibDirs").orEmpty().split(File.pathSeparator).filter { it.isNotBlank() }.map(::File)

    @Test
    fun `the build hands the test every packaged ABI of libdta-agent`() {
        val libs = libDirs().flatMap { d -> d.walkTopDown().filter { it.extension == "so" }.toList() }
        assertTrue(libs.isNotEmpty(), "no .so found under dta.nativeLibDirs=${libDirs()}")
        val abis = libs.map { it.parentFile.name }.toSet()
        assertEquals(setOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64"), abis, "packaged ABIs: $libs")
    }

    @Test
    fun `every packaged so is 16 KB aligned in LOAD and RELRO`() {
        val libs = libDirs().flatMap { d -> d.walkTopDown().filter { it.extension == "so" }.toList() }
        assertTrue(libs.isNotEmpty(), "no .so found under dta.nativeLibDirs=${libDirs()}")
        val problems = libs.flatMap { check(it) }
        assertTrue(problems.isEmpty(), "libraries not 16 KB aligned:\n" + problems.joinToString("\n") { "  ${it.lib}: ${it.what}" })
    }

    @Test
    fun `the checker flags a 4 KB library`() {
        val bad = elf64(loadAlign = 4096, relroVaddr = 0x1000, relroMemsz = 0x800)
        val problems = check(bad, "bad.so")
        assertTrue(problems.any { "p_align" in it.what }, "$problems")
        assertTrue(problems.any { "RELRO" in it.what }, "$problems")
    }

    @Test
    fun `the checker accepts an aligned library`() {
        val ok = elf64(loadAlign = 16384, relroVaddr = 0x4000, relroMemsz = 0x4000)
        assertEquals(emptyList(), check(ok, "ok.so"))
    }

    private fun check(f: File): List<Problem> = check(f.readBytes(), "${f.parentFile.name}/${f.name}")

    private fun check(bytes: ByteArray, name: String): List<Problem> {
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(b.get(0).toInt() == 0x7f && b.get(1).toInt() == 'E'.code) { "$name is not ELF" }
        val is64 = b.get(4).toInt() == 2
        val phoff = if (is64) b.getLong(0x20) else b.getInt(0x1C).toLong()
        val phentsize = b.getShort(if (is64) 0x36 else 0x2A).toInt()
        val phnum = b.getShort(if (is64) 0x38 else 0x2C).toInt()
        val out = mutableListOf<Problem>()
        for (i in 0 until phnum) {
            val o = (phoff + i.toLong() * phentsize).toInt()
            val type = b.getInt(o)
            val vaddr: Long; val memsz: Long; val align: Long
            if (is64) { vaddr = b.getLong(o + 0x10); memsz = b.getLong(o + 0x28); align = b.getLong(o + 0x30) }
            else { vaddr = b.getInt(o + 0x08).toLong(); memsz = b.getInt(o + 0x14).toLong(); align = b.getInt(o + 0x1C).toLong() }
            when (type) {
                1 -> if (align < page) out += Problem(name, "LOAD p_align=0x${align.toString(16)} < 0x4000")
                0x6474e552 -> {
                    // Only the END must be on a page: the linker rounds the start down, but a RELRO end
                    // inside a 16 KB page cannot be protected without touching the writable data after it.
                    if ((vaddr + memsz) % page != 0L) out += Problem(name, "RELRO end 0x${(vaddr + memsz).toString(16)} not 16 KB aligned")
                }
            }
        }
        return out
    }

    /** Minimal ELF64 with one LOAD and one GNU_RELRO header. */
    private fun elf64(loadAlign: Long, relroVaddr: Long, relroMemsz: Long): ByteArray {
        val b = ByteBuffer.allocate(64 + 56 * 2).order(ByteOrder.LITTLE_ENDIAN)
        b.put(0, 0x7f); b.put(1, 'E'.code.toByte()); b.put(2, 'L'.code.toByte()); b.put(3, 'F'.code.toByte()); b.put(4, 2)
        b.putLong(0x20, 64); b.putShort(0x36, 56); b.putShort(0x38, 2)
        b.putInt(64, 1); b.putLong(64 + 0x30, loadAlign)
        b.putInt(64 + 56, 0x6474e552); b.putLong(64 + 56 + 0x10, relroVaddr); b.putLong(64 + 56 + 0x28, relroMemsz)
        return b.array()
    }
}
