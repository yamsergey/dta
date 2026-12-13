package io.yamsergey.dta.protocol.wire

import java.util.concurrent.CompletableFuture

/**
 * Sends one at a time, in the order enqueued. The JDK WebSocket refuses a send while the
 * previous one is pending ("Send pending"); every sender of ours shares this queue instead of
 * guarding it alone. A failed send fails only its own future.
 */
class SendQueue {
    private val lock = Any()
    private var last: CompletableFuture<*> = CompletableFuture.completedFuture(null)

    fun <T> enqueue(send: () -> CompletableFuture<T>): CompletableFuture<T> = synchronized(lock) {
        val next = last.handle { _, _ -> null }.thenCompose { attempt(send, 0) }
        last = next
        next
    }

    /**
     * D-225: the JDK WebSocket completes a send's future before it clears its own "pending" flag, so the
     * send the queue starts on that completion can meet "Send pending" though nothing else sends. That
     * answer means "not yet": try again a moment later, a bounded number of times.
     */
    private fun <T> attempt(send: () -> CompletableFuture<T>, tried: Int): CompletableFuture<T> {
        val result = try { send() } catch (e: IllegalStateException) { CompletableFuture.failedFuture(e) }
        return result.handle { value, error ->
            val cause = (error as? java.util.concurrent.CompletionException)?.cause ?: error
            if (cause is IllegalStateException && cause.message == "Send pending" && tried < MAX_RETRIES) {
                val later = CompletableFuture<T>()
                CompletableFuture.delayedExecutor(RETRY_MS, java.util.concurrent.TimeUnit.MILLISECONDS).execute {
                    attempt(send, tried + 1).whenComplete { v, e -> if (e != null) later.completeExceptionally(e) else later.complete(v) }
                }
                later
            } else if (error != null) CompletableFuture.failedFuture<T>(cause)
            else CompletableFuture.completedFuture(value)
        }.thenCompose { it }
    }

    private companion object {
        const val RETRY_MS = 2L
        const val MAX_RETRIES = 500
    }
}
