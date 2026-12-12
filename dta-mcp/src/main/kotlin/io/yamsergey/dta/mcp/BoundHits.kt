package io.yamsergey.dta.mcp

import java.util.concurrent.CopyOnWriteArrayList

/**
 * Every time the agent server's bound cuts an answer or falls back to `tooLarge` (077 R3): a line in `mcp.log`, a counter
 * per operation (`boundHits` in the daemon status as agents read it) and a record. With 077 the bound is a safety net, so
 * a hit means an operation answered more than it should have: tests fail on any (NoBoundHits).
 */
class BoundHits(@Volatile var log: (String) -> Unit = {}) {
    data class Record(val op: String, val bytes: Int, val bound: Int, val kind: String, val timeMs: Long)

    private val records = CopyOnWriteArrayList<Record>()

    fun record(op: String, bytes: Int, bound: Int, kind: String) {
        val r = Record(op, bytes, bound, kind, System.currentTimeMillis())
        records += r
        runCatching { log("bound hit: op=$op kind=$kind bytes=$bytes bound=$bound") }
    }

    /** Hits per operation. */
    fun counts(): Map<String, Int> = records.groupingBy { it.op }.eachCount()

    fun records(): List<Record> = records.toList()

    fun reset() = records.clear()

    companion object {
        /** The process's counter: the servers' [ResultBound]s write here, the daemon status and the tests read it. */
        val shared = BoundHits()
    }
}
