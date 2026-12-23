package com.music.spotui.di

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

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

/** One deadline across metadata, all search variants, shared lookups and extraction.
 * Await the shared job from outside its scope so slow cancellation cannot strand the UI.
 */
internal suspend fun <T> awaitMusicResolution(
    budgetMs: Long = 25_000L,
    onInterrupted: () -> Unit,
    onTimeout: () -> Unit,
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
    if (outcome == null) onTimeout()
    return outcome?.getOrNull()
}
