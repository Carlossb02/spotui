package com.music.spotui.di

import com.music.spotui.util.SharedWork
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Episodes have an authoritative recording. No song search, Drive links or music cooldowns. */
internal class PodcastPlayback<T : Any>(
    scope: CoroutineScope,
    private val ttlSeconds: (T) -> Long,
    private val now: () -> Long = System::currentTimeMillis,
) {
    companion object {
        private val idPattern = Regex("[a-zA-Z0-9_-]{11}")
        fun videoId(query: String): String? = query.takeIf { it.startsWith("yt_ep:") }
            ?.removePrefix("yt_ep:")?.substringBefore('|')?.takeIf(idPattern::matches)
    }

    private data class Key(val id: String, val quality: String, val generation: Long)
    private val work = SharedWork<Key, T?>(scope)
    private val cache = LinkedHashMap<Key, Pair<Long, T>>()
    private var generation = 0L

    fun cancelAll() = work.cancelAll()
    suspend fun cancelAllAndJoin() = work.cancelAllAndJoin()

    fun clear() = synchronized(cache) {
        generation++
        cache.clear()
    }

    fun invalidate(query: String, matches: (T) -> Boolean = { true }) {
        val id = videoId(query) ?: return
        synchronized(cache) {
            cache.entries.removeAll { it.key.id == id && matches(it.value.second) }
        }
    }

    suspend fun resolve(query: String, quality: String, active: Boolean, load: suspend (String) -> T?): T? {
        val id = videoId(query) ?: return null
        repeat(if (active) 3 else 1) { attempt ->
            if (attempt > 0) delay(1000L * attempt)
            val key = synchronized(cache) { Key(id, quality, generation) }
            work.await(key) {
                synchronized(cache) {
                    cache[key]?.takeIf { it.first > now() }?.let { return@await it.second }
                }
                val data = try {
                    withTimeoutOrNull(20_000L) { load(id) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                } ?: return@await null
                val ttl = (ttlSeconds(data) - 120L).coerceAtMost(21_600L)
                synchronized(cache) {
                    if (ttl > 0 && generation == key.generation) {
                        cache[key] = (now() + ttl * 1000L) to data
                        if (cache.size > 12) cache.remove(cache.keys.first())
                    }
                }
                data
            }?.let { return it }
        }
        return null
    }
}
