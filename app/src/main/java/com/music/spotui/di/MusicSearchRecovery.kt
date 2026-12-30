package com.music.spotui.di

import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Delay only uncached network starts during a sequence of rapid skips. */
internal class MusicSkipWindow(private val now: () -> Long = { System.nanoTime() / 1_000_000L }) {
    private var last: String? = null
    private var selectedAt = 0L
    private var rapid = false

    @Synchronized fun select(song: String) {
        val time = now()
        rapid = last != null && last != song && time - selectedAt in 0L..1200L
        selectedAt = time
        last = song
    }

    @Synchronized fun remaining(song: String): Long =
        if (rapid && last == song) (220L - (now() - selectedAt)).coerceIn(0L, 220L) else 0L
}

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
    private val speculative = AtomicLong()
    private val speculativeRejections = AtomicLong()
    val backgroundCount get() = speculative.get()
    val backgroundRejections get() = speculativeRejections.get()
    private val failures = AtomicLong()
    val failureCount get() = failures.get()
    private val probe = Mutex()
    // Only sustained traffic is slowed. Primary taps never wait for the background budget.
    private val recentStarts = java.util.ArrayDeque<Long>()
    private var nextBackground = 0L
    private var nextVariant = 0L
    private var nextAfterRefusal = 0L
    private var cautiousUntil = 0L
    private val paced = AtomicLong()
    val pacedCount get() = paced.get()

    // Space starts, not cached reads or audio transfers. A tap never queues behind
    // a sleeping preload. Recheck after waking in case another request was refused.
    private suspend fun admit(
        interactive: Boolean,
        variant: Boolean,
        pause: suspend (Long) -> Unit,
        awaitPromotion: (suspend (Long) -> Boolean)?,
    ): Boolean {
        var priority = interactive
        var counted = false
        while (true) {
            val sleep = synchronized(this) {
                val time = now()
                if (resumeAt.get() > time) return false
                while (recentStarts.isNotEmpty() && time - recentStarts.first !in 0L until 4000L)
                    recentStarts.removeFirst()
                val cautious = time < cautiousUntil
                // Slow only bursts of primary requests. Variants still run in original order.
                val burstDue = if (recentStarts.size >= 6) recentStarts.last() + 350L else 0L
                val due = maxOf(burstDue, if (priority) 0L else nextBackground,
                    if (variant) nextVariant else 0L,
                    if (cautious) nextAfterRefusal else 0L)
                if (due <= time) {
                    recentStarts.addLast(time)
                    val sustained = recentStarts.size >= 5
                    nextVariant = time + if (sustained) 350L else 160L
                    nextBackground = time + when { cautious -> 950L; sustained -> 650L; else -> 300L }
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
    @Volatile private var deferBackgroundUntil = 0L
    fun deferPreload() = now() < deferBackgroundUntil

    // Only an actual server refusal may extend the global deadline. A lost
    // response must release the probe and leave unrelated tracks eligible.
    @Synchronized private fun finishProbe(before: Long, answered: Boolean) {
        if (before != failureCount) return
        refusals = 0
        if (answered) deferBackgroundUntil = 0L
        else {
            stalledProbes.incrementAndGet()
            deferBackgroundUntil = now() + 8_000L
        }
    }

    // After a refusal allow a single recovery request before resuming parallel search.
    suspend fun <T> search(
        interactive: Boolean = true,
        pause: suspend (Long) -> Unit = { delay(it) },
        awaitPromotion: (suspend (Long) -> Boolean)? = null,
        variant: Boolean = false,
        request: suspend () -> List<T>?,
    ): List<T> {
        if (remainingMs() > 0 || !interactive && deferPreload()) return emptyList()
        suspend fun send(): List<T>? {
            if (!interactive) speculative.incrementAndGet()
            return request()
        }
        if (recovering) {
            probe.withLock {
                if (recovering) {
                    if (!admit(interactive, variant, pause, awaitPromotion)) return emptyList()
                    val before = failureCount
                    val result = musicStage(probeMs, {}) { send() }
                    finishProbe(before, result != null)
                    if (result != null || before != failureCount || !interactive) return result.orEmpty()
                    // Retry this exact query once outside the lock using the normal
                    // transport. Other tracks no longer depend on this result.
                }
            }
        }
        if (!admit(interactive, variant, pause, awaitPromotion) || recovering) return emptyList()
        return send().orEmpty()
    }

    @Synchronized fun refused(status: Int, retryAfter: String?, html: Boolean = false, reason: String? = null, background: Boolean = false) {
        if (background) speculativeRejections.incrementAndGet()
        lastRefusal = "HTTP " + status + (reason?.let { " · " + it } ?: "")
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
        val deadline = resumeAt.updateAndGet { maxOf(it, until) }
        // Leave the first search after a rejection to the player. A queue
        // running on its own can resume even if the user never taps anything.
        deferBackgroundUntil = deadline.coerceAtMost(Long.MAX_VALUE - 8_000L) + 8_000L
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
        // A persistent refusal must not keep one playback request alive forever.
        // Count extended deadlines too, so another caller cannot renew this loop.
        var windows = if (keepRetrying) 2 else 1
        while (active() && windows-- > 0) {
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
