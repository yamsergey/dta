package io.yamsergey.dta.present.core

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * dta-present-core runs inside the app on the phone (feature 081): no class may reference what Android's
 * runtime lacks or has only on newer API levels. Scanned from the compiled classes (constant pool text and
 * descriptors), so a use that compiles on the JDK still fails here.
 */
class AndroidSafetyTest {
    private val forbidden = listOf(
        "javax/xml", "java/time", "java/net/http", "java/nio/file",
        // URLDecoder.decode(String, Charset) (and its URLEncoder twin) is Java 10+; Android has only the charset-name overload.
        "(Ljava/lang/String;Ljava/nio/charset/Charset;)Ljava/lang/String;",
    )

    private fun classFiles(): List<File> {
        val roots = System.getProperty("java.class.path").split(File.pathSeparator).map(::File)
            .filter { it.isDirectory && it.path.replace(File.separatorChar, '/').endsWith("dta-present-core/build/classes/kotlin/main") }
        return roots.flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == "class" }.toList() }
    }

    @Test
    fun `the module's classes are found`() {
        assertTrue(classFiles().isNotEmpty(), "no compiled class of dta-present-core on the test classpath")
    }

    @Test
    fun `no class references what Android lacks`() {
        val offenders = classFiles().flatMap { file ->
            // Class files keep names as modified UTF-8 in the constant pool: ASCII-compatible for these names.
            val text = String(file.readBytes(), Charsets.ISO_8859_1)
            forbidden.filter { text.contains(it) }.map { "${file.name}: $it" }
        }
        assertTrue(offenders.isEmpty(), "Android-unsafe references:\n" + offenders.joinToString("\n"))
    }
}
