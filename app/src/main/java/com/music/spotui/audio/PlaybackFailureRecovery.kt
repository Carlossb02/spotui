package com.music.spotui.audio

internal enum class PlaybackFailureRecovery {
    KEEP_SELECTED, RETRY_PREPARED_AUDIO, RESOLVE_SOURCE, WAIT_FOR_SOURCE;

    companion object {
        private val delaysMs = longArrayOf(200L, 900L, 2_500L, 6_000L, 15_000L, 30_000L, 60_000L)

        fun retryDelayMs(failedAttempts: Int): Long =
            delaysMs[failedAttempts.coerceIn(0, delaysMs.lastIndex)]

        fun forMusic(
            refreshedSources: Int,
            retriedPreparedAudio: Boolean,
            playbackRequested: Boolean,
            expiredUrl: Boolean,
            interruptedConnection: Boolean,
            remoteAudio: Boolean,
        ): PlaybackFailureRecovery = when {
            !playbackRequested -> KEEP_SELECTED
            expiredUrl && refreshedSources < 2 -> RESOLVE_SOURCE
            !expiredUrl && interruptedConnection && !retriedPreparedAudio -> RETRY_PREPARED_AUDIO
            !expiredUrl && interruptedConnection && refreshedSources < 2 -> RESOLVE_SOURCE
            remoteAudio -> WAIT_FOR_SOURCE
            else -> KEEP_SELECTED
        }
    }
}
