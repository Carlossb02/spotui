package com.music.spotui.di

import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.delay
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** A ready/cancelled middle slot must not let later slots bypass an earlier one. */
internal class PreloadTurn {
    companion object {
        fun cooldown(durationMs: Long?) = durationMs?.takeIf { it > 0 }?.coerceAtMost(30_000L) ?: 30_000L
    }
    val started = CompletableDeferred<Long>()
    fun markStarted() { started.complete(System.nanoTime() / 1_000_000L) }

    val resolved = CompletableDeferred<Unit>()
    val released = CompletableDeferred<Unit>()
    private val approachingEnd = CompletableDeferred<Unit>()

    fun expedite() { approachingEnd.complete(Unit) }

    fun retryDelay(backoff: Long, next: Boolean): Long = when {
        approachingEnd.isCompleted -> backoff.coerceAtMost(2_000L)
        next -> backoff.coerceAtMost(6_000L)
        else -> backoff
    }

    suspend fun waitForRetry(ms: Long) {
        if (approachingEnd.isCompleted) delay(ms.coerceAtMost(2_000L))
        else withTimeoutOrNull(ms) { approachingEnd.await() }
    }

    fun finish() {
        markStarted()
        resolved.complete(Unit)
        released.complete(Unit)
    }
}

internal enum class PreloadWrite { DONE, RETRY, RENEW }

/** Audio writes cannot hold up resolution of the following recording. */
internal class PlaybackPreloadPipeline(
    private val waitForRetry: (suspend (Long) -> Unit)? = null,
) {
    private val resolutions = Semaphore(1)
    private val writes = Semaphore(1)
    // Only the immediate successor can use the second slot, and only on recovery.
    private val headLookup = Semaphore(1)
    private val headWrite = Semaphore(1)

    private suspend fun <T> runStage(normal: Semaphore, reserve: Semaphore, urgent: Boolean,
        action: suspend () -> T): T {
        if (!urgent) return normal.withPermit { action() }
        if (!normal.tryAcquire()) return reserve.withPermit { action() }
        return try { action() } finally { normal.release() }
    }

    suspend fun <T : Any> prepare(
        resolve: suspend () -> T?,
        retryResolution: () -> Boolean = { false },
        beforeCompleteCache: suspend () -> Boolean = { true },
        onResolved: () -> Unit = {},
        turn: PreloadTurn = PreloadTurn(),
        earlier: List<PreloadTurn> = emptyList(),
        keepPending: () -> Boolean = { false },
        nextInQueue: () -> Boolean = { false },
        onRetry: (Long) -> Unit = {},
        cache: suspend (T) -> PreloadWrite,
    ) {
        var backoff = 2_000L
        var first = true
        var renewed = false
        do {
            var rejected = false
            val complete = try {
                attempt(resolve, retryResolution, beforeCompleteCache, { value ->
                    cache(value).also { rejected = it == PreloadWrite.RENEW }
                }, turn, earlier,
                    urgent = { !first && nextInQueue() }, nextInQueue = nextInQueue) {
                    if (first) onResolved()
                }
            } finally {
                // All further attempts are independent of later tracks.
                turn.finish()
            }
            if (complete || !keepPending()) return
            first = false
            // A replacement URL gets one immediate attempt. Persistent failures
            // still back off, including any rate limits enforced by the resolver.
            val waitMs = if (rejected && !renewed) {
                renewed = true
                0L
            } else turn.retryDelay(backoff, nextInQueue())
            onRetry(waitMs)
            if (waitForRetry != null) waitForRetry.invoke(waitMs) else turn.waitForRetry(waitMs)
            if (waitMs > 0) backoff = (backoff * 2).coerceAtMost(30_000L)
        } while (keepPending())
    }

    private suspend fun <T : Any> attempt(
        resolve: suspend () -> T?,
        retryResolution: () -> Boolean,
        beforeCompleteCache: suspend () -> Boolean,
        cache: suspend (T) -> PreloadWrite,
        turn: PreloadTurn,
        earlier: List<PreloadTurn>,
        urgent: () -> Boolean,
        nextInQueue: () -> Boolean,
        onResolved: () -> Unit,
    ): Boolean {
        earlier.forEach { it.resolved.await() }
        val initial = try {
            runStage(resolutions, headLookup, urgent(), resolve)
        } finally {
            turn.resolved.complete(Unit)
            onResolved()
        }
        // Resolve ahead, but start the first write strictly in queue order.
        earlier.forEach { it.released.await() }
        val value = initial ?: if (retryResolution()) {
            delay(600)
            runStage(resolutions, headLookup, nextInQueue()) { if (retryResolution()) resolve() else null }
        } else null
        if (value == null) return false

        var failures = 0
        while (beforeCompleteCache()) {
            when (runStage(writes, headWrite, urgent() || failures > 0 && nextInQueue()) { cache(value) }) {
                PreloadWrite.DONE -> return true
                PreloadWrite.RENEW -> return false
                PreloadWrite.RETRY -> {
                    failures++
                    if (failures >= 3) return false
                    // Keep priority for a brief interruption, then let later songs
                    // proceed during the final backoff. Never hold the IO permit here.
                    if (failures == 2) turn.released.complete(Unit)
                    delay(400L * failures)
                }
            }
        }
        return false
    }
}

// A live network can still hand us a dead CDN endpoint. Do not retry that URL forever.
internal class EmptyPreloadReads {
    private var previous: String? = null
    fun shouldRenew(url: String, bytes: Long, failure: Exception, online: Boolean): Boolean {
        val noData = online && bytes == 0L && failure is java.io.IOException &&
            (failure !is java.io.InterruptedIOException || failure is java.net.SocketTimeoutException)
        val repeated = noData && previous == url
        previous = url.takeIf { noData && !repeated }
        return repeated
    }
}
