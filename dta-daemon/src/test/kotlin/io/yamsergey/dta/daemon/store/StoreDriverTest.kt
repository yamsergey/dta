package io.yamsergey.dta.daemon.store

import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.sql.DriverManager
import java.sql.SQLException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Feature 076 A0: the SQLite driver is willena's (SQLite3MultipleCiphers). The history store needs
 * FTS5 with the trigram tokenizer and `dbstat` (as before) and an encrypted file that opens only
 * with its key, given in the URL.
 */
class StoreDriverTest {
    @TempDir
    lateinit var dir: File

    private val hex = "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff"
    private val wrong = "ffeeddccbbaa99887766554433221100ffeeddccbbaa99887766554433221100"

    private fun keyed(file: File, key: String?) =
        DriverManager.getConnection(if (key == null) "jdbc:sqlite:${file.path}" else "jdbc:sqlite:file:${file.path}?cipher=aegis&key=x'$key'")

    private fun <T> query(c: java.sql.Connection, sql: String, read: (java.sql.ResultSet) -> T): T =
        c.createStatement().use { st -> st.executeQuery(sql).use { rs -> rs.next(); read(rs) } }

    @Test
    fun `FTS5 trigram and dbstat are compiled in`() {
        DriverManager.getConnection("jdbc:sqlite:${File(dir, "plain.db").path}").use { c ->
            c.createStatement().use { st ->
                st.execute("CREATE VIRTUAL TABLE w USING fts5(t, tokenize='trigram')")
                st.execute("INSERT INTO w(t) VALUES ('hello world')")
            }
            assertEquals(1, query(c, "SELECT count(*) FROM w WHERE w MATCH 'llo wo'") { it.getInt(1) })
            assertTrue(query(c, "SELECT count(*) FROM dbstat") { it.getInt(1) } > 0)
        }
    }

    @Test
    fun `the aegis cipher with a key in the URL round-trips and the file holds no plaintext`() {
        val file = File(dir, "enc.db")
        keyed(file, hex).use { c ->
            c.createStatement().use { st ->
                st.execute("PRAGMA journal_mode=WAL")
                st.execute("CREATE TABLE t(v TEXT)")
                st.execute("INSERT INTO t VALUES ('SEEDSECRET076')")
            }
        }
        keyed(file, hex).use { c -> assertEquals("SEEDSECRET076", query(c, "SELECT v FROM t") { it.getString(1) }) }
        assertFalse(String(file.readBytes(), Charsets.ISO_8859_1).contains("SEEDSECRET076"))
    }

    @Test
    fun `a wrong key and no key give NOTADB`() {
        val file = File(dir, "enc2.db")
        keyed(file, hex).use { c -> c.createStatement().use { it.execute("CREATE TABLE t(v TEXT)") } }
        for (key in listOf(wrong, null)) {
            val e = runCatching { keyed(file, key).use { c -> query(c, "SELECT count(*) FROM t") { it.getInt(1) } } }.exceptionOrNull()
            assertTrue(e is SQLException, "key=$key: expected SQLException, got $e")
            assertTrue(e.message.orEmpty().contains("NOTADB", ignoreCase = true) || e.message.orEmpty().contains("not a database", ignoreCase = true), "key=$key: ${e.message}")
        }
    }
}
