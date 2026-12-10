package io.yamsergey.dta.daemon.store

import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.sql.DriverManager
import kotlin.test.Test

class AttachProbeTest {
    @TempDir lateinit var dir: File
    @Test
    fun probe() {
        val hex = "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff"
        val enc = File(dir, "s b/enc.db").also { it.parentFile.mkdirs() }
        DriverManager.getConnection("jdbc:sqlite:file:${enc.path}?cipher=aegis&key=x'$hex'").use { c -> c.createStatement().use { it.execute("PRAGMA journal_mode=WAL"); it.execute("CREATE TABLE t(v)"); it.execute("INSERT INTO t VALUES (1),(2)") } }
        for (url in listOf("jdbc:sqlite:${File(dir, "plain1.db").path}", "jdbc:sqlite:file:${File(dir, "plain2.db").path}")) {
            val r = runCatching {
                DriverManager.getConnection(url).use { c ->
                    c.createStatement().use { it.execute("CREATE TABLE u(v)") }
                    c.prepareStatement("ATTACH DATABASE ? AS s").use { it.setString(1, "file:${enc.path}?cipher=aegis&key=x'$hex'"); it.execute() }
                    c.createStatement().use { it.execute("INSERT INTO main.u SELECT v FROM s.t") ; it.executeQuery("select count(*) from main.u").use { r -> r.next(); r.getInt(1) } }
                }
            }
            println("PROBE $url -> ${r.getOrElse { "FAIL ${it.message}" }}")
        }
    }
}
