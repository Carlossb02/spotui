package com.music.spotui.audio

internal enum class PlaybackFailureRecovery {
    KEEP_SELECTED, RETRY_PREPARED_AUDIO, RESOLVE_SOURCE;

    companion object {
        fun forMusic(
            alreadyRetried: Boolean,
            playbackRequested: Boolean,
            expiredUrl: Boolean,
            interruptedConnection: Boolean,
        ): PlaybackFailureRecovery = when {
            alreadyRetried || !playbackRequested -> KEEP_SELECTED
            expiredUrl -> RESOLVE_SOURCE
            interruptedConnection -> RETRY_PREPARED_AUDIO
            else -> KEEP_SELECTED
        }
    }
}
