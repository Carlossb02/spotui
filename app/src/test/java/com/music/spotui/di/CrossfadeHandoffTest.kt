package com.music.spotui.di

import com.music.spotui.audio.YouTubeVolume
import com.music.spotui.data.entity.SongsModel
import org.junit.Assert.*
import org.junit.Test

class CrossfadeHandoffTest {
    @Test fun preparationMuteAndLostFocusLeaveTheQueueAlone() {
        val transition = CrossfadeHandoff()
        assertFalse(transition.claim(false, 1f, true))
        assertFalse(transition.claim(true, 0f, true))
        assertFalse(transition.claim(true, Float.NaN, true))
        assertFalse(transition.claim(true, 0.2f, false))
        assertFalse(transition.promoted)
        assertTrue(transition.claim(true, 0.00001f, true))
    }

    @Test fun firstAudibleFrameSelectsBOnceForBothVolumeCurves() {
        for (natural in listOf(false, true)) {
            val transition = CrossfadeHandoff()
            val changes = (0..400).filter { tick ->
                val gain = YouTubeVolume.crossfadeGains(tick / 400f, natural).second
                transition.claim(true, gain, true)
            }
            assertEquals(listOf(1), changes)
        }
    }

    @Test fun skipDuringOverlapDoesNotRestartManualBOrReselectItAtTheEnd() {
        val songs = (1..3).map { SongsModel().copy(id = it, url = "test/" + it) }
        val queue = PlaybackQueueOrder()
        queue.replace(listOf(songs[0], songs[2]), false)
        queue.enqueue(listOf(songs[1]), 0, true)
        val transition = CrossfadeHandoff()
        var cursor = 0
        if (transition.claim(true, 0.1f, true)) cursor = queue.select(1, cursor)
        assertEquals(songs[1], queue.songs[cursor])
        cursor = queue.select(cursor + 1, cursor)
        if (transition.claim(true, 1f, true)) cursor = queue.select(1, cursor)
        assertEquals(songs[2], queue.songs[cursor])
    }

    @Test fun repeatedSongUsesItsOwnTransitionAndBufferingDoesNotReclaimIt() {
        repeat(2) {
            val transition = CrossfadeHandoff()
            assertTrue(transition.claim(true, 0.01f, true))
            assertFalse(transition.claim(false, 0.2f, true))
            assertFalse(transition.claim(true, 0.5f, true))
        }
    }
}
