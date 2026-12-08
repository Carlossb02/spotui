package com.music.spotui.audio

import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackFailureRecoveryTest {
    @Test
    fun renewsAnExpiredUrlWithinTheSelectionBudget() {
        assertEquals(PlaybackFailureRecovery.RESOLVE_SOURCE,
            PlaybackFailureRecovery.forMusic(0, false, true, true, false))
        assertEquals(PlaybackFailureRecovery.RESOLVE_SOURCE,
            PlaybackFailureRecovery.forMusic(1, true, true, true, false))
        assertEquals(PlaybackFailureRecovery.KEEP_SELECTED,
            PlaybackFailureRecovery.forMusic(2, false, true, true, false))
    }

    @Test
    fun aConnectionInterruptionRetriesThePreparedRecordingWithoutResolving() {
        assertEquals(PlaybackFailureRecovery.RETRY_PREPARED_AUDIO,
            PlaybackFailureRecovery.forMusic(0, false, true, false, true))
        assertEquals(PlaybackFailureRecovery.RESOLVE_SOURCE,
            PlaybackFailureRecovery.forMusic(0, true, true, false, true))
        assertEquals(PlaybackFailureRecovery.KEEP_SELECTED,
            PlaybackFailureRecovery.forMusic(2, true, true, false, true))
    }

    @Test
    fun pausedAndUnrecoverablePlaybackKeepTheCurrentSelection() {
        assertEquals(PlaybackFailureRecovery.KEEP_SELECTED,
            PlaybackFailureRecovery.forMusic(0, false, false, true, true))
        assertEquals(PlaybackFailureRecovery.KEEP_SELECTED,
            PlaybackFailureRecovery.forMusic(0, false, true, false, false))
    }
}
