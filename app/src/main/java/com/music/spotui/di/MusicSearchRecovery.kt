package com.music.spotui.di

import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Shared by playback, stories and prefetch. Never sleep while holding a network permit. */
internal class MusicSearchRecovery(
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val resumeAt = AtomicLong(0)
    fun remainingMs(): Long = (resumeAt.get() - now()).coerceAtLeast(0)

    @Volatile var lastResponse = ""
        private set
    private val failures = AtomicLong()
    val failureCount get() = failures.get()
    private val probe = Mutex()
    @Volatile private var refusals = 0

    // After a refusal allow a single recovery request before resuming parallel search.
    suspend fun <T> search(request: suspend (freshConnection: Boolean) -> List<T>): List<T> {
        if (remainingMs() > 0) return emptyList()
        if (refusals == 0) return request(false)
        return probe.withLock {
            if (remainingMs() > 0) return@withLock emptyList()
            val before = resumeAt.get()
            val result = request(refusals > 0)
            synchronized(this) {
                if (resumeAt.get() == before && result.isNotEmpty()) refusals = 0
            }
            result
        }
    }

    @Synchronized fun refused(status: Int, retryAfter: String?, html: Boolean = false) {
        failures.incrementAndGet()
        lastResponse = when {
            html -> "YouTube devolvió HTML en vez de resultados (HTTP " + status + ")"
            status == 403 -> "YouTube denegó el acceso (HTTP 403)"
            status == 429 -> "YouTube limitó las búsquedas (HTTP 429)"
            status == 503 -> "YouTube no disponible (HTTP 503)"
            else -> "Error de búsqueda HTTP " + status
        }
        val time = now()
        val seconds = retryAfter?.trim()?.toLongOrNull()?.takeIf { it >= 0 }
        val date = retryAfter?.let { value ->
            if (seconds != null) null else runCatching {
                java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US)
                    .parse(value)?.time
            }.getOrNull()
        }
        // Parallel failures during one cooldown count as a single incident.
        if (resumeAt.get() <= time) refusals = (refusals + 1).coerceAtMost(6)
        val fallbackMs = (1_000L shl (refusals - 1).coerceAtLeast(0)).coerceAtMost(30_000L)
        val until = when {
            seconds != null -> time + seconds.coerceAtMost((Long.MAX_VALUE - time) / 1000) * 1000
            date != null -> date
            status == 503 -> time + fallbackMs.coerceAtLeast(2_000L)
            else -> time + fallbackMs
        }.coerceAtLeast(time + 1_000L)
        resumeAt.updateAndGet { maxOf(it, until) }
    }

    suspend fun <T : Any> recover(
        active: () -> Boolean,
        wait: suspend (Long) -> Unit = { delay(it) },
        keepRetrying: Boolean = false,
        lookup: suspend () -> T?,
    ): T? {
        lookup()?.let { return it }
        while (active()) {
            val remaining = remainingMs()
            if (remaining == 0L || (!keepRetrying && remaining > 60_000L)) return null
            wait(remaining)
            if (!active()) return null
            if (remainingMs() == 0L) lookup()?.let { return it }
            if (!keepRetrying) return null
        }
        return null
    }
}

internal fun StreamSelectionInfo.reusableVideo(wantExplicit: Boolean?): String? =
    videoId.takeIf {
        recordingMatch && mode == "Automatic" && it.matches(Regex("[A-Za-z0-9_-]{11}")) &&
            (wantExplicit == null || explicit == wantExplicit)
    }
