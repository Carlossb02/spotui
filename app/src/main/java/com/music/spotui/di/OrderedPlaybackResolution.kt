package com.music.spotui.di

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

// Space attempts from their start, including time already spent on an unsuccessful lookup.
// A fast failure keeps its original backoff. Server-directed cooldowns are handled separately.
internal fun musicRetryDelay(attempt: Int, elapsedMs: Long): Long =
    (attempt * 1_000L - elapsedMs.coerceAtLeast(0L)).coerceAtLeast(150L)

/** Resolve concurrently, but consume in rank order: fastest never replaces best match. */
internal suspend fun <T, R : Any> orderedFirstNotNull(
    candidates: List<T>,
    parallelism: Int,
    thirdDelayMs: Long = 0L,
    resolve: suspend (T, Int) -> R?,
): R? = supervisorScope {
    val permits = Semaphore(parallelism)
    val bestReady = AtomicInteger(candidates.size)
    val firstFinished = CompletableDeferred<Unit>()
    val jobs = candidates.mapIndexed { index, candidate ->
        async {
            // A fast rejection frees capacity immediately. A success makes lower
            // ranks unnecessary, even while a preferred recording is still pending.
            if (index == 2 && thirdDelayMs > 0) {
                withTimeoutOrNull(thirdDelayMs) { firstFinished.await() }
            }
            permits.withPermit {
                if (index > bestReady.get()) return@withPermit null
                val result = resolve(candidate, index)
                if (result != null) bestReady.updateAndGet { minOf(it, index) }
                if (index < 2) firstFinished.complete(Unit)
                result
            }
        }
    }
    try {
        for (job in jobs) job.await()?.let { return@supervisorScope it }
        null
    } finally {
        jobs.forEach { it.cancel() }
    }
}
