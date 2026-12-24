package com.music.spotui.di

import java.util.concurrent.ConcurrentHashMap

/** A complete local span needs its original identity, even after the URL expires. */
internal data class QueueAudio<I>(val input: I, val url: String, val key: String,
    val bytes: Long, val source: String, val quality: String, val videoId: String?) {
    fun reusable(current: I, linkedVideo: String?, covered: (String, Long) -> Boolean): Boolean =
        bytes > 0 && current == input && (linkedVideo == null || linkedVideo == videoId) &&
            covered(key, bytes)
}

internal class PreparedPlaybackCache<K, I, V : Any> {
    private data class Entry<I, V>(val input: I, val value: V, val expiresAt: Long)
    private val entries = ConcurrentHashMap<K, Entry<I, V>>()

    fun put(key: K, input: I, value: V, expiresAt: Long) {
        entries[key] = Entry(input, value, expiresAt)
    }

    fun get(key: K, input: I, now: Long): V? = entries[key]?.takeIf {
        it.input == input && it.expiresAt > now + 30_000L
    }?.value

    fun remove(key: K) { entries.remove(key) }
    fun clear() { entries.clear() }
}
