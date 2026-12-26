package com.music.spotui.di

import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Shared by playback, stories and prefetch. Never sleep while holding a network permit. */
internal class MusicSearchRecovery(
    private val probeMs: Long = 3_500L,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val resumeAt = AtomicLong(0)
    fun remainingMs(): Long = (resumeAt.get() - now()).coerceAtLeast(0)

    @Volatile var lastResponse = ""
        private set
    @Volatile var lastRefusal = ""
        private set
    private val failures = AtomicLong()
    val failureCount get() = failures.get()
    private val probe = Mutex()
    private var nextBackground = 0L
    private var nextAfterRefusal = 0L
    private var cautiousUntil = 0L
    private val paced = AtomicLong()
    val pacedCount get() = paced.get()

    // Space starts, not cached reads or audio transfers. A tap never queues behind
    // a sleeping preload. Recheck after waking in case another request was refused.
    private suspend fun admit(
        interactive: Boolean,
        pause: suspend (Long) -> Unit,
        awaitPromotion: (suspend (Long) -> Boolean)?,
    ): Boolean {
        var priority = interactive
        var counted = false
        while (true) {
            val sleep = synchronized(this) {
                val time = now()
                if (resumeAt.get() > time) return false
                val cautious = time < cautiousUntil
                val due = maxOf(if (priority) 0L else nextBackground,
                    if (cautious) nextAfterRefusal else 0L)
                if (due <= time) {
                    nextBackground = time + if (cautious) 950L else 300L
                    if (cautious) nextAfterRefusal = time + 250L
                    return true
                }
                due - time
            }
            if (!counted) paced.incrementAndGet()
            counted = true
            if (!priority && awaitPromotion != null) priority = awaitPromotion(sleep)
            else pause(sleep)
        }
    }
    @Volatile private var refusals = 0

    val recovering get() = refusals > 0
    private val stalledProbes = AtomicLong()
    val probeFailures get() = stalledProbes.get()
    private var consecutiveStalls = 0

    // After a refusal allow a single recovery request before resuming parallel search.
    suspend fun <T> search(
        interactive: Boolean = true,
        pause: suspend (Long) -> Unit = { delay(it) },
        awaitPromotion: (suspend (Long) -> Boolean)? = null,
        request: suspend (freshConnection: Boolean) -> List<T>?,
    ): List<T> {
        if (remainingMs() > 0) return emptyList()
        if (recovering) {
            probe.withLock {
                // A successful probe releases the queue. Do not serialize the
                // entire backlog or count a valid empty result as a broken link.
                if (recovering) {
                    if (!admit(interactive, pause, awaitPromotion)) return emptyList()
                    val before = failureCount
                    val result = musicStage(probeMs, {}) { request(true) }
                    synchronized(this) {
                        if (before == failureCount) {
                            if (result != null) {
                                refusals = 0
                                consecutiveStalls = 0
                            } else {
                                // One bounded retry per recovery window, not per
                                // waiting query. Do not count transport loss as HTTP 403.
                                stalledProbes.incrementAndGet()
                                consecutiveStalls = (consecutiveStalls + 1).coerceAtMost(5)
                                val backoff = 1_000L shl (consecutiveStalls - 1)
                                resumeAt.updateAndGet { maxOf(it, now() + backoff) }
                                lastResponse = "Sin respuesta al comprobar la conexión con YouTube"
                            }
                        }
                    }
                    return result.orEmpty()
                }
            }
        }
        if (!admit(interactive, pause, awaitPromotion) || recovering) return emptyList()
        return request(false).orEmpty()
    }

    @Synchronized fun refused(status: Int, retryAfter: String?, html: Boolean = false, reason: String? = null) {
        lastRefusal = "HTTP " + status + (reason?.let { " · " + it } ?: "")
        failures.incrementAndGet()
        consecutiveStalls = 0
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
        val deadline = resumeAt.updateAndGet { maxOf(it, until) }
        cautiousUntil = deadline.coerceAtMost(Long.MAX_VALUE - 60_000L) + 60_000L
    }

    suspend fun <T : Any> recover(
        active: () -> Boolean,
        wait: suspend (Long) -> Unit = { delay(it) },
        keepRetrying: Boolean = false,
        lookup: suspend () -> T?,
    ): T? {
        var before = failureCount
        lookup()?.let { return it }
        while (active()) {
            val remaining = remainingMs()
            // The cooldown may expire while metadata or a second candidate is
            // still resolving. A refusal during this lookup still warrants a retry.
            if (remaining == 0L && failureCount == before) return null
            if (!keepRetrying && remaining > 60_000L) return null
            if (remaining > 0L) wait(remaining)
            if (!active()) return null
            if (remainingMs() == 0L) {
                before = failureCount
                lookup()?.let { return it }
            }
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
