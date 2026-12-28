package io.yamsergey.dta.daemon.store

import io.yamsergey.dta.protocol.network.EpochCloseReason

/** One epoch as the count of held entries needs it. */
internal class HeldEpoch(val store: HostStore, val id: String, val journalId: String, val openedMs: Long, val reason: EpochCloseReason?, val entries: Int)

/**
 * 081 (D-431): the app's entries across [stores], each once. "Keep on disk" turned leaves two epochs of one journal that
 * hold the same records (the one left on disk and the one that reads the journal on): of the older one only what lies
 * outside the record numbers the newer ones hold is counted. An epoch closed for any other reason holds records of its own.
 */
internal fun heldOnce(stores: List<HostStore>, deviceKey: String, packageName: String): Map<String, Long> = buildMap {
    stores.flatMap { it.held(deviceKey, packageName) }.groupBy { it.journalId }.values.forEach { epochs ->
        val newestFirst = epochs.sortedByDescending { it.openedMs }
        val covered = HashMap<String, MutableList<LongRange>>()
        for (e in newestFirst) {
            var mine = e.entries.toLong()
            val copy = e !== newestFirst.first() && (e.reason == null || e.reason == EpochCloseReason.STORAGE_SWITCHED)
            val runs = if (newestFirst.size > 1) e.store.runs(e.id) else emptyList()
            for (run in runs) {
                val held = e.store.numbers(e.id, run.runId) ?: continue
                if (copy) for (range in covered[run.runId].orEmpty()) {
                    val shared = maxOf(held.first, range.first)..minOf(held.last, range.last)
                    if (!shared.isEmpty()) mine -= e.store.countIn(e.id, run.runId, shared)
                }
                covered.getOrPut(run.runId) { mutableListOf() }.let { ranges ->
                    val merged = (ranges + listOf(held)).sortedBy { it.first }.fold(mutableListOf<LongRange>()) { out, r ->
                        val last = out.lastOrNull()
                        if (last != null && r.first <= last.last + 1) out[out.lastIndex] = last.first..maxOf(last.last, r.last) else out += r
                        out
                    }
                    ranges.clear(); ranges += merged
                }
            }
            put(e.id, mine.coerceAtLeast(0))
        }
    }
}
