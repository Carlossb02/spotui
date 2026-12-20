package com.music.spotui.di

import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.delay
import kotlinx.coroutines.CompletableDeferred

/** A ready/cancelled middle slot must not let later slots bypass an earlier one. */
internal class PreloadTurn {
    val resolved = CompletableDeferred<Unit>()
    val released = CompletableDeferred<Unit>()

    fun finish() {
        resolved.complete(Unit)
        released.complete(Unit)
    }
}

internal enum class PreloadWrite { DONE, RETRY }

/** Audio writes cannot hold up resolution of the following recording. */
internal class PlaybackPreloadPipeline {
    private val resolutions = Semaphore(1)
    private val writes = Semaphore(1)

    suspend fun <T : Any> prepare(
        resolve: suspend () -> T?,
        retryResolution: () -> Boolean = { false },
        beforeCompleteCache: suspend () -> Boolean = { true },
        onResolved: () -> Unit = {},
        turn: PreloadTurn = PreloadTurn(),
        earlier: List<PreloadTurn> = emptyList(),
        cache: suspend (T) -> PreloadWrite,
    ) {
        try {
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
            if (value == null) return

            var failures = 0
            while (beforeCompleteCache()) {
                when (writes.withPermit { cache(value) }) {
                    PreloadWrite.DONE -> return
                    PreloadWrite.RETRY -> {
                        failures++
                        if (failures >= 3) return
                        // Keep priority for a brief interruption, then let later songs
                        // proceed during the final backoff. Never hold the IO permit here.
                        if (failures == 2) turn.released.complete(Unit)
                        delay(400L * failures)
                    }
                }
            }
        } finally {
            turn.finish()
        }
    }
}
