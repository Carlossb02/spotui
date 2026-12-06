package com.music.spotui.di

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Prepare one candidate ahead of ranking. This owns work, never the decision. */
internal class PlaybackWarmup<Key : Any>(
    private val scope: CoroutineScope,
    private val prepare: suspend (Key) -> Unit,
) {
    private var primed: Pair<Key, Job>? = null

    fun start(key: Key) {
        if (primed?.first == key) return
        close()
        primed = key to scope.launch {
            try {
                prepare(key)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Optional work must not change the ordinary attempt on failure.
            }
        }
    }

    fun retain(keys: Collection<Key>) {
        val active = primed ?: return
        if (active.first !in keys) close()
    }

    fun close() {
        primed?.second?.cancel()
        primed = null
    }
}
