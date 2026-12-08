package com.music.spotui.audio

import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackFailureRecoveryTest {
    @Test
    fun renewsAnExpiredUrlOnlyOnceForTheSameSelection() {
        assertEquals(PlaybackFailureRecovery.RESOLVE_SOURCE,
            PlaybackFailureRecovery.forMusic(false, true, true, false))
        assertEquals(PlaybackFailureRecovery.KEEP_SELECTED,
            PlaybackFailureRecovery.forMusic(true, true, true, false))
    }

    @Test
    fun aConnectionInterruptionRetriesThePreparedRecordingWithoutResolving() {
        assertEquals(PlaybackFailureRecovery.RETRY_PREPARED_AUDIO,
            PlaybackFailureRecovery.forMusic(false, true, false, true))
        assertEquals(PlaybackFailureRecovery.KEEP_SELECTED,
            PlaybackFailureRecovery.forMusic(true, true, false, true))
    }

    @Test
    fun pausedAndUnrecoverablePlaybackKeepTheCurrentSelection() {
        assertEquals(PlaybackFailureRecovery.KEEP_SELECTED,
            PlaybackFailureRecovery.forMusic(false, false, true, true))
        assertEquals(PlaybackFailureRecovery.KEEP_SELECTED,
            PlaybackFailureRecovery.forMusic(false, true, false, false))
    }
}
