package com.music.spotui.di

import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.delay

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
        cache: suspend (T) -> PreloadWrite,
    ) {
        val initial = try {
            resolutions.withPermit { resolve() }
        } finally {
            onResolved()
        }
        // Release the next song before backing off on a transient lookup miss.
        val value = initial ?: if (retryResolution()) {
            delay(600)
            resolutions.withPermit { if (retryResolution()) resolve() else null }
        } else null
        if (value == null) return
        // A single permit covers the entire recording. A later resolution can
        // finish in parallel, but it must never interrupt a healthy transfer.
        var failures = 0
        while (beforeCompleteCache()) {
            when (writes.withPermit { cache(value) }) {
                PreloadWrite.DONE -> return
                PreloadWrite.RETRY -> {
                    if (++failures >= 3) return
                    delay(400L * failures)
                }
            }
        }
    }
}
