package com.music.spotui.ui.notification

import com.music.spotui.data.entity.SongsModel
import org.junit.Assert.assertEquals
import org.junit.Test

class AutoPlaybackPolicyTest {
    private val music = SongsModel().copy(id = 7, url = "spotify:track:track")
    private val episode = SongsModel().copy(id = 7, url = "yt_ep:episode")

    @Test fun staleQueueDoesNotReplaceEpisodeWithSong() {
        assertEquals(listOf(episode, music) to 0, resumeQueue(episode, listOf(music), 0))
        assertEquals(listOf(episode) to 0, resumeQueue(episode, emptyList(), 0))
    }

    @Test fun restoredQueueUsesUrlAndKeepsDuplicatePosition() {
        val queue = listOf(music, episode, episode)
        assertEquals(queue to 1, resumeQueue(episode, queue, 0))
        assertEquals(queue to 2, resumeQueue(episode, queue, 2))
    }

    @Test fun browsingIsNotAPlaybackCommand() {
        ManualPlaybackRun.close()
        try {
            ManualPlaybackRun.startFromController()
            assertEquals(true, ManualPlaybackRun.opened)
            assertEquals(false, ManualPlaybackRun.visible)
        } finally { ManualPlaybackRun.close() }
    }
}
