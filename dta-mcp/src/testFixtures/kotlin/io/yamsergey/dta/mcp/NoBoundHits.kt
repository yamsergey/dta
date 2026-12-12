package io.yamsergey.dta.mcp

import org.junit.jupiter.api.extension.AfterAllCallback
import org.junit.jupiter.api.extension.BeforeAllCallback
import org.junit.jupiter.api.extension.ExtensionContext

/**
 * 077 A3: a suite fails when the agent server's bound cut or replaced any answer while it ran (`@ExtendWith(NoBoundHits::class)`).
 * With 077 the bound is a safety net: every operation answers within it or states what it left out and how to get it.
 * A test that cuts on purpose gives its [ResultBound] a counter of its own.
 */
class NoBoundHits : BeforeAllCallback, AfterAllCallback {
    override fun beforeAll(context: ExtensionContext) = BoundHits.shared.reset()

    override fun afterAll(context: ExtensionContext) = verify(BoundHits.shared)

    companion object {
        /** Throws, naming every hit, when [hits] holds one. */
        fun verify(hits: BoundHits) {
            val all = hits.records()
            if (all.isEmpty()) return
            throw AssertionError(
                "the agent server's bound was hit ${all.size} time(s): " +
                    all.joinToString("; ") { "${it.op} (${it.kind}, ${it.bytes} bytes over a bound of ${it.bound})" } +
                    ". An operation answered more than it should have: give it narrowing, an overview or an output file.",
            )
        }
    }
}
