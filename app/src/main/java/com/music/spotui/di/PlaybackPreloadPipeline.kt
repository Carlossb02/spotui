package com.music.spotui.di

import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.delay
import kotlinx.coroutines.yield

internal enum class PreloadWrite { DONE, YIELDED, RETRY }

/** Audio writes cannot hold up resolution of the following recording. */
internal class PlaybackPreloadPipeline {
    private val resolutions = Semaphore(1)
    private val writes = Semaphore(1)
    private val prefixes = java.util.concurrent.atomic.AtomicInteger()
    val prefixWaiting: Boolean get() = prefixes.get() > 0

    suspend fun <T : Any> prepare(
        resolve: suspend () -> T?,
        completeCache: (suspend (T) -> PreloadWrite)? = null,
        retryResolution: () -> Boolean = { false },
        beforeCompleteCache: suspend () -> Boolean = { true },
        onResolved: () -> Unit = {},
        cache: suspend (T) -> Unit,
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
        prefixes.incrementAndGet()
        try {
            writes.withPermit { cache(value) }
        } finally {
            prefixes.decrementAndGet()
        }
        if (completeCache == null) return
        // Let already runnable prefixes take the writer without sleeping on an idle network.
        yield()
        var failures = 0
        while (beforeCompleteCache()) {
            when (writes.withPermit { completeCache(value) }) {
                PreloadWrite.DONE -> return
                // The waiting prefix now owns the semaphore. Rejoin behind it.
                PreloadWrite.YIELDED -> yield()
                PreloadWrite.RETRY -> {
                    if (++failures >= 3) return
                    delay(400L * failures)
                }
            }
        }
    }
}
