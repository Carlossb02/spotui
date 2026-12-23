package com.music.spotui.di

import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.delay

/** Shared by playback, stories and prefetch. Never sleep while holding a network permit. */
internal class MusicSearchRecovery(
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val resumeAt = AtomicLong(0)
    fun remainingMs(): Long = (resumeAt.get() - now()).coerceAtLeast(0)

    fun refused(status: Int, retryAfter: String?) {
        val time = now()
        val seconds = retryAfter?.trim()?.toLongOrNull()?.takeIf { it >= 0 }
        val date = retryAfter?.let { value ->
            if (seconds != null) null else runCatching {
                java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US)
                    .parse(value)?.time
            }.getOrNull()
        }
        val until = when {
            seconds != null -> time + seconds.coerceAtMost((Long.MAX_VALUE - time) / 1000) * 1000
            date != null -> date
            status == 503 -> time + 5_000L
            else -> time + 30_000L
        }.coerceAtLeast(time + 1_000L)
        resumeAt.updateAndGet { maxOf(it, until) }
    }

    suspend fun <T : Any> recover(
        active: () -> Boolean,
        wait: suspend (Long) -> Unit = { delay(it) },
        lookup: suspend () -> T?,
    ): T? {
        lookup()?.let { return it }
        val remaining = remainingMs()
        if (!active() || remaining !in 1..60_000L) return null
        wait(remaining)
        return if (active() && remainingMs() == 0L) lookup() else null
    }
}

internal fun StreamSelectionInfo.reusableVideo(wantExplicit: Boolean?): String? =
    videoId.takeIf {
        recordingMatch && mode == "Automatic" && it.matches(Regex("[A-Za-z0-9_-]{11}")) &&
            (wantExplicit == null || explicit == wantExplicit)
    }
