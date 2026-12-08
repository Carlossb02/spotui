package com.music.spotui.audio

internal enum class PlaybackFailureRecovery {
    KEEP_SELECTED, RETRY_PREPARED_AUDIO, RESOLVE_SOURCE;

    companion object {
        fun forMusic(
            refreshedSources: Int,
            retriedPreparedAudio: Boolean,
            playbackRequested: Boolean,
            expiredUrl: Boolean,
            interruptedConnection: Boolean,
        ): PlaybackFailureRecovery = when {
            !playbackRequested -> KEEP_SELECTED
            expiredUrl && refreshedSources < 2 -> RESOLVE_SOURCE
            !expiredUrl && interruptedConnection && !retriedPreparedAudio -> RETRY_PREPARED_AUDIO
            !expiredUrl && interruptedConnection && refreshedSources < 2 -> RESOLVE_SOURCE
            else -> KEEP_SELECTED
        }
    }
}
