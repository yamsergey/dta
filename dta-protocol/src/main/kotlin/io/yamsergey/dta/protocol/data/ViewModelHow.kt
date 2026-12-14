package io.yamsergey.dta.protocol.data

import io.yamsergey.dta.protocol.answers.OmittedItem
import io.yamsergey.dta.protocol.ops.ClientKind

/**
 * D-270: how to read on a list or map a value shows only the first page of, in the syntax of the surface that asks: the command line's own
 * command and flags, an agent's tool and parameters. Only parameters that surface accepts. It never offers `output` as the whole value: a file of
 * the listing is cut at the same page.
 */
object ViewModelHow {
    /** Items of a list or map one read of the app gives (a page). */
    const val PAGE = 200

    fun text(kind: ClientKind?, omitted: List<OmittedItem>): String = omitted.joinToString("; ") { o ->
        val read = if (kind == ClientKind.CLI) "dta runtime viewmodel ${o.part} --offset ${o.next} --limit $PAGE" else "runtime_viewmodel part=${o.part} offset=${o.next} limit=$PAGE"
        "$read reads the next page of ${o.list} (${o.count} left)"
    }
}
