package com.music.spotui.audio

internal enum class PlaybackFailureRecovery {
    KEEP_SELECTED, RETRY_PREPARED_AUDIO, RESOLVE_SOURCE;

    companion object {
        const val RESOLUTION_RETRY_DELAY_MS = 200L
        const val RECOVERY_TIMEOUT_MS = 15_000L
        const val OFFLINE_WAIT_MS = 15_000L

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
            remoteAudio && refreshedSources == 0 -> RESOLVE_SOURCE
            else -> KEEP_SELECTED
        }
    }
}
