package com.music.spotui.audio

import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackFailureRecoveryTest {
    @Test
    fun renewsAnExpiredUrlWithinTheSelectionBudget() {
        assertEquals(PlaybackFailureRecovery.RESOLVE_SOURCE,
            PlaybackFailureRecovery.forMusic(0, false, true, true, false, true))
        assertEquals(PlaybackFailureRecovery.RESOLVE_SOURCE,
            PlaybackFailureRecovery.forMusic(1, true, true, true, false, true))
        assertEquals(PlaybackFailureRecovery.WAIT_FOR_SOURCE,
            PlaybackFailureRecovery.forMusic(2, false, true, true, false, true))
    }

    @Test
    fun aConnectionInterruptionRetriesThePreparedRecordingWithoutResolving() {
        assertEquals(PlaybackFailureRecovery.RETRY_PREPARED_AUDIO,
            PlaybackFailureRecovery.forMusic(0, false, true, false, true, true))
        assertEquals(PlaybackFailureRecovery.RESOLVE_SOURCE,
            PlaybackFailureRecovery.forMusic(0, true, true, false, true, true))
        assertEquals(PlaybackFailureRecovery.WAIT_FOR_SOURCE,
            PlaybackFailureRecovery.forMusic(2, true, true, false, true, true))
    }

    @Test
    fun pausedAndUnrecoverablePlaybackKeepTheCurrentSelection() {
        assertEquals(PlaybackFailureRecovery.KEEP_SELECTED,
            PlaybackFailureRecovery.forMusic(0, false, false, true, true, true))
        assertEquals(PlaybackFailureRecovery.KEEP_SELECTED,
            PlaybackFailureRecovery.forMusic(0, false, true, false, false, false))
        assertEquals(PlaybackFailureRecovery.WAIT_FOR_SOURCE,
            PlaybackFailureRecovery.forMusic(0, false, true, false, false, true))
    }

    @Test
    fun keepsRetryingWithABoundedInterval() {
        assertEquals(200L, PlaybackFailureRecovery.retryDelayMs(0))
        assertEquals(900L, PlaybackFailureRecovery.retryDelayMs(1))
        assertEquals(2_500L, PlaybackFailureRecovery.retryDelayMs(2))
        assertEquals(60_000L, PlaybackFailureRecovery.retryDelayMs(Int.MAX_VALUE))
    }
}
