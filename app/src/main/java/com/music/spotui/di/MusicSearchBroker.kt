package com.music.spotui.di

import com.music.spotui.util.ExpiringLruCache
import com.music.spotui.util.SharedWork
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** No normalization: wording, filter, session and invalidation generation all matter.
 * A fresh selection has its own memo, shared only across stages of that selection. */
internal data class SearchRequest(
    val text: String, val filter: String, val session: Long, val epoch: Long,
)

// A duplicate ID can carry different edition, title or duration metadata.
internal fun <T : Any> sameSearchHits(first: List<T>, next: List<T>): Boolean =
    first.size == next.size && first.indices.all { first[it] === next[it] }

internal typealias SearchRound<T> = MutableMap<SearchRequest, List<T>>

/**
 * While a queue entry is pending, a retry of the byte transfer belongs to the
 * same search. Only raw hits travel to playback, never a winner or signed URL.
 * Taking the round consumes it so a later replay starts a new selection.
 */
internal class QueueSearchRounds<T> {
    private val pending = LinkedHashMap<String, SearchRound<T>>()

    @Synchronized fun preload(song: String): SearchRound<T> {
        val round = pending.getOrPut(song) { java.util.concurrent.ConcurrentHashMap() }
        // The queue supports up to five preloads. Bound late cancellation races too.
        while (pending.size > 5) pending.remove(pending.keys.first())
        return round
    }

    @Synchronized fun take(song: String): SearchRound<T> =
        pending.remove(song) ?: java.util.concurrent.ConcurrentHashMap()

    @Synchronized fun retain(songs: Set<String>) { pending.keys.retainAll(songs) }
    @Synchronized fun remove(song: String) { pending.remove(song) }
    @Synchronized fun clear() { pending.clear() }
}

internal class MusicSearchBroker<T>(scope: CoroutineScope) {
    private val cache = ExpiringLruCache<SearchRequest, List<T>>(128, 75_000L)
    private data class Flight(val request: SearchRequest, val fresh: Boolean)
    private val work = SharedWork<Flight, List<T>>(scope)
    private val foreground = mutableMapOf<Flight, Int>()
    private val changes = MutableStateFlow(0L)
    private var backgroundBusy = false
    val reused = AtomicLong()

    fun clear() = cache.clear()

    // Playback can join the whole resolution upstream of the per-query broker.
    fun playbackChanged() {
        synchronized(foreground) { changes.value++ }
    }

    // A listener can join after acquire() while the producer is still being paced.
    suspend fun awaitPromotion(request: SearchRequest, fresh: Boolean, timeoutMs: Long, playing: () -> Boolean = { false }): Boolean {
        val key = Flight(request, fresh)
        return withTimeoutOrNull(timeoutMs) {
            changes.first { playing() || synchronized(foreground) { key in foreground } }
            true
        } ?: false
    }

    // At most one background request can occupy the two transport slots.
    // Joining a waiting preload promotes that exact flight without starting it twice.
    private suspend fun acquire(key: Flight, playing: () -> Boolean): Boolean {
        while (true) {
            val version = synchronized(foreground) {
                if (key in foreground || playing()) return false
                if (!backgroundBusy && foreground.isEmpty()) {
                    backgroundBusy = true
                    return true
                }
                changes.value
            }
            changes.first { it != version }
        }
    }

    suspend fun search(
        request: SearchRequest,
        interactive: Boolean,
        round: MutableMap<SearchRequest, List<T>>? = null,
        exhausted: (List<T>) -> Boolean = { false },
        playing: () -> Boolean = { false },
        fetch: suspend () -> List<T>,
    ): List<T> {
        fun cached() = if (round == null) cache.get(request) else round[request]?.takeUnless(exhausted)
        cached()?.let { reused.incrementAndGet(); return it }
        val key = Flight(request, round != null)
        if (interactive) synchronized(foreground) {
            foreground[key] = (foreground[key] ?: 0) + 1
            changes.value++
        }
        try {
            val result = work.result(key) {
                val background = acquire(key, playing)
                try {
                    cached()?.let { reused.incrementAndGet(); return@result it }
                    currentCoroutineContext().ensureActive()
                    fetch().toList().also {
                        currentCoroutineContext().ensureActive()
                        if (round == null && it.isNotEmpty()) cache.put(request, it)
                    }
                } finally {
                    if (background) synchronized(foreground) {
                        backgroundBusy = false
                        changes.value++
                    }
                }
            }
            if (result.reused) reused.incrementAndGet()
            if (round != null && result.value.isNotEmpty()) round[request] = result.value
            return result.value
        } finally {
            if (interactive) synchronized(foreground) {
                val remaining = foreground.getValue(key) - 1
                if (remaining == 0) foreground.remove(key) else foreground[key] = remaining
                changes.value++
            }
        }
    }
}
