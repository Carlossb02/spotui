package com.music.spotui.providers

import com.metrolist.innertube.YouTube
import com.music.spotui.util.ExpiringLruCache
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong

/** Admission for catalogue metadata only. Audio lookups never acquire this lock. */
internal class PodcastSearchTraffic<T : Any>(
    private val busy: () -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {
    private val results = ExpiringLruCache<Triple<String, String, Long>, T>(64, 90_000L, now)
    private val gate = Mutex()
    private var nextStart = 0L
    private var blockedUntil = 0L
    private val calls = AtomicLong()
    private val refusals = AtomicLong()

    fun report() = "Catálogo de pódcasts · peticiones: " + calls.get() + " · rechazos: " + refusals.get()

    suspend fun lookup(query: String, filter: String, session: Long, fetch: suspend () -> Result<T>): T? {
        val key = Triple(query, filter, session)
        results.get(key)?.let { return it }
        return gate.withLock {
            results.get(key)?.let { return@withLock it }
            while (true) {
                val time = now()
                if (time < blockedUntil) return@withLock null
                if (!busy() && time >= nextStart) break
                pause(if (time < nextStart) nextStart - time else 150L)
            }
            currentCoroutineContext().ensureActive()
            calls.incrementAndGet()
            nextStart = now() + 400L
            val response = fetch()
            currentCoroutineContext().ensureActive()
            val failure = response.exceptionOrNull()
            if (failure is YouTube.SearchRefused) {
                refusals.incrementAndGet()
                val time = now()
                val retry = failure.retryAfter?.trim()
                val seconds = retry?.toLongOrNull()?.takeIf { it >= 0 }
                val deadline = if (seconds != null) {
                    time + seconds.coerceAtMost((Long.MAX_VALUE - time) / 1000) * 1000
                } else retry?.let {
                    runCatching { java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz",
                        java.util.Locale.US).parse(it)?.time }.getOrNull()
                }
                blockedUntil = maxOf(time + 30_000L, deadline ?: 0L)
            }
            response.getOrNull()?.also { results.put(key, it) }
        }
    }
}
