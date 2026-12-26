package com.music.spotui.di

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

/** Concurrent timeouts on one pool should retire it once, never once per variant. */
internal class SearchTransportRenewal(private val clock: () -> Long = { System.nanoTime() / 1_000_000L }) {
    @Volatile var generation = 0L
        private set
    private var lastRotation: Long? = null

    @Synchronized fun rotate(observed: Long?, replace: () -> Unit): Boolean {
        val now = clock()
        if (observed != null && (observed != generation ||
                lastRotation?.let { now - it < 15_000L } == true)) return false
        replace()
        generation++
        lastRotation = now
        return true
    }
}

/** Retry the same query once after a stalled request. Release the slot between attempts. */
internal class BoundedMusicSearch(
    concurrency: Int = 4,
    private val timeoutMs: Long = 4_000L,
) {
    private val slots = Semaphore(concurrency)

    suspend fun <T> run(onTimeout: (Int) -> Unit, search: suspend () -> List<T>): List<T> {
        repeat(2) { attempt ->
            // Queueing behind background lookups is part of the deadline too.
            val result = withTimeoutOrNull(timeoutMs) {
                slots.withPermit {
                    search().also { currentCoroutineContext().ensureActive() }
                }
            }
            if (result != null) return result
            onTimeout(attempt + 1)
        }
        return emptyList()
    }
}

/**
 * An individual request can have a longer transport timeout than the entire
 * playback request. A stalled transport must not consume the next source's turn.
 * Keep successful empty/null responses separate from a real timeout.
 */
internal suspend fun <T> musicStage(
    budgetMs: Long, onStall: () -> Unit, operation: suspend () -> T,
): T? {
    val result = withTimeoutOrNull(budgetMs) {
        val value = operation()
        currentCoroutineContext().ensureActive()
        Result.success(value)
    }
    if (result == null) onStall()
    return result?.getOrThrow()
}

/** One deadline across metadata, all search variants, shared lookups and extraction.
 * Await the shared job from outside its scope so slow cancellation cannot strand the UI.
 */
internal suspend fun <T> awaitMusicResolution(
    budgetMs: Long = 25_000L,
    onInterrupted: () -> Unit,
    onTimeout: () -> Unit,
    retryIfActive: () -> Boolean = { false },
    recover: suspend () -> T? = { null },
    lookup: suspend () -> T?,
): T? {
    // Distinguish a normal miss from an expired deadline.
    val outcome = withTimeoutOrNull(budgetMs) {
        try {
            Result.success(lookup())
        } catch (cancelled: CancellationException) {
            // A shared producer can disappear while this tap is still active.
            // A skip, stop or the deadline itself must never resurrect playback.
            currentCoroutineContext().ensureActive()
            onInterrupted()
            try {
                Result.success(lookup())
            } catch (again: CancellationException) {
                currentCoroutineContext().ensureActive()
                Result.success(null)
            }
        }
    }
    if (outcome != null) return outcome.getOrNull()
    currentCoroutineContext().ensureActive()
    if (retryIfActive()) {
        recover()?.let { return it }
        currentCoroutineContext().ensureActive()
        if (retryIfActive()) {
            // One fresh wait only. A second stall never recursively retries.
            return awaitMusicResolution(budgetMs, onInterrupted, onTimeout, lookup = lookup)
        }
        return null
    }
    onTimeout()
    return null
}
