package com.music.spotui.di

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
    resolve: suspend (T, Int) -> R?,
): R? = supervisorScope {
    val permits = Semaphore(parallelism)
    val jobs = candidates.mapIndexed { index, candidate ->
        async { permits.withPermit { resolve(candidate, index) } }
    }
    try {
        for (job in jobs) job.await()?.let { return@supervisorScope it }
        null
    } finally {
        jobs.forEach { it.cancel() }
    }
}
