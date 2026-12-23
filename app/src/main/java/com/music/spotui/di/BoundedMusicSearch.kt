package com.music.spotui.di

import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

/** Retry the same query once after a stalled request. Release the slot between attempts. */
internal class BoundedMusicSearch(
    concurrency: Int = 4,
    private val timeoutMs: Long = 6_000L,
) {
    private val slots = Semaphore(concurrency)

    suspend fun <T> run(onTimeout: (Int) -> Unit, search: suspend () -> List<T>): List<T> {
        repeat(2) { attempt ->
            val result = slots.withPermit { withTimeoutOrNull(timeoutMs) { search() } }
            if (result != null) return result
            onTimeout(attempt + 1)
        }
        return emptyList()
    }
}
