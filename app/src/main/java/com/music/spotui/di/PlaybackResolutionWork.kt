package com.music.spotui.di

import com.music.spotui.util.SharedWork
import kotlinx.coroutines.CoroutineScope

/** A play request can reuse a preload, but it must still get the foreground retry budget. */
internal class PlaybackResolutionWork<K, V : Any>(scope: CoroutineScope) {
    private data class Attempt<V>(val value: V?, val foreground: Boolean)
    private val work = SharedWork<Pair<K, Boolean>, Attempt<V>>(scope)

    suspend fun resolve(key: K, foreground: Boolean, run: suspend () -> V?): V? {
        val attempt = work.await(key to false) { Attempt(run(), foreground) }
        if (attempt.value != null || !foreground || attempt.foreground) return attempt.value

        // Join other foreground callers recovering the same unsuccessful preload.
        return work.await(key to true) { Attempt(run(), foreground = true) }.value
    }

    fun cancel(key: K) {
        work.cancel(key to false)
        work.cancel(key to true)
    }

    fun cancelAll() = work.cancelAll()
    suspend fun cancelAllAndJoin() = work.cancelAllAndJoin()
}
