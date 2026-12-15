package com.music.spotui.di

import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.delay

/** Audio writes cannot hold up resolution of the following recording. */
internal class PlaybackPreloadPipeline {
    private val resolutions = Semaphore(1)
    private val writes = Semaphore(1)
    private val prefixes = java.util.concurrent.atomic.AtomicInteger()
    val prefixWaiting: Boolean get() = prefixes.get() > 0

    suspend fun <T : Any> prepare(
        resolve: suspend () -> T?,
        completeCache: (suspend (T) -> Unit)? = null,
        beforeCompleteCache: suspend () -> Boolean = { true },
        onResolved: () -> Unit = {},
        cache: suspend (T) -> Unit,
    ) {
        val value = try {
            resolutions.withPermit { resolve() }
        } finally {
            onResolved()
        } ?: return
        prefixes.incrementAndGet()
        try {
            writes.withPermit { cache(value) }
        } finally {
            prefixes.decrementAndGet()
        }
        if (completeCache != null) {
            delay(1_500)
            if (beforeCompleteCache()) writes.withPermit { completeCache(value) }
        }
    }
}
