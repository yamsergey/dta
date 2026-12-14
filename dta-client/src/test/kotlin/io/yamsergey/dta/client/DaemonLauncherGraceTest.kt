package io.yamsergey.dta.client

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * D-273: a daemon that has only just started, or is busy loading, does not answer the first dial; a client that came a moment earlier used to stop
 * it as "hung" (SIGTERM), taking the daemon of every other client with it. A young daemon is waited for; only one silent past the boot grace is stopped.
 */
class DaemonLauncherGraceTest {
    @TempDir
    lateinit var root: File

    @Test
    fun `a daemon that has only just started is waited for, and stopped only when it stays silent past the boot grace`() {
        val retired = mutableListOf<String>()
        var waits = 0
        val home = DtaHome(root)
        home.daemonDir.mkdirs()
        File(home.daemonDir, "daemon.json").writeText("""{"pid":4242,"port":1,"version":"0.10.0","build":"b"}""")
        File(home.daemonDir, "token").writeText("t")
        var age = 1.seconds
        val l = DaemonLauncher(
            home = home, spawner = DaemonSpawner { _, _, _ -> throw DaemonStartException("no spawn in this test") }, isAlive = { true }, isOurs = { true },
            dial = { _, _, _, _ -> throw java.io.IOException("no hello yet") }, ageOf = { age },
            retirer = { pid, why -> retired += "$pid $why (after $waits waits)"; null },
            pause = { waits++; age += 20.seconds },
        )
        assertFailsWith<DaemonStartException> { runBlocking { l.ensure(io.yamsergey.dta.protocol.ops.ClientKind.CLI) } }
        assertEquals(true, waits >= 3, "waited while young: $waits")
        assertEquals(true, retired.isNotEmpty(), retired.toString())
        assertEquals(true, retired.first().contains("after 3 waits"), "stopped only once it was past the grace: ${retired.first()}")
    }

    @Test
    fun `a daemon that has run for minutes and does not answer is stopped at once`() {
        val retired = mutableListOf<String>()
        var waits = 0
        val home = DtaHome(root)
        home.daemonDir.mkdirs()
        File(home.daemonDir, "daemon.json").writeText("""{"pid":4242,"port":1,"version":"0.10.0","build":"b"}""")
        File(home.daemonDir, "token").writeText("t")
        val l = DaemonLauncher(
            home = home, spawner = DaemonSpawner { _, _, _ -> throw DaemonStartException("no spawn in this test") }, isAlive = { true }, isOurs = { true },
            dial = { _, _, _, _ -> throw java.io.IOException("no hello") }, ageOf = { 10.minutes },
            retirer = { pid, why -> retired += "$pid $why"; null }, pause = { waits++ },
        )
        assertFailsWith<DaemonStartException> { runBlocking { l.ensure(io.yamsergey.dta.protocol.ops.ClientKind.CLI) } }
        assertEquals(0, waits, "no wait for an old daemon")
        assertEquals(true, retired.isNotEmpty(), "stopped: $retired")
    }
}
