package com.music.spotui.di

import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.delay
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** A ready/cancelled middle slot must not let later slots bypass an earlier one. */
internal class PreloadTurn {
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
        do {
            val complete = try {
                attempt(resolve, retryResolution, beforeCompleteCache, cache, turn, earlier) {
                    if (first) onResolved()
                }
            } finally {
                // All further attempts are independent of later tracks.
                turn.finish()
            }
            if (complete || !keepPending()) return
            first = false
            val waitMs = turn.retryDelay(backoff, nextInQueue())
            onRetry(waitMs)
            if (waitForRetry != null) waitForRetry.invoke(waitMs) else turn.waitForRetry(waitMs)
            backoff = (backoff * 2).coerceAtMost(30_000L)
        } while (keepPending())
    }

    private suspend fun <T : Any> attempt(
        resolve: suspend () -> T?,
        retryResolution: () -> Boolean,
        beforeCompleteCache: suspend () -> Boolean,
        cache: suspend (T) -> PreloadWrite,
        turn: PreloadTurn,
        earlier: List<PreloadTurn>,
        onResolved: () -> Unit,
    ): Boolean {
        earlier.forEach { it.resolved.await() }
        val initial = try {
            resolutions.withPermit { resolve() }
        } finally {
            turn.resolved.complete(Unit)
            onResolved()
        }
        // Resolve ahead, but start the first write strictly in queue order.
        earlier.forEach { it.released.await() }
        val value = initial ?: if (retryResolution()) {
            delay(600)
            resolutions.withPermit { if (retryResolution()) resolve() else null }
        } else null
        if (value == null) return false

        var failures = 0
        while (beforeCompleteCache()) {
            when (writes.withPermit { cache(value) }) {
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
