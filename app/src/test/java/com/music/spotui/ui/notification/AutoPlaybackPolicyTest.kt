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

    @Test fun coldResumeKeepsSavedPositionAndOnlyFallsBackToAValidCursor() {
        assertEquals(episode to 12345L, autoResumePoint(episode to 12345L, listOf(music), 0))
        assertEquals(music to 0L, autoResumePoint(null, listOf(music), 0))
        assertEquals(null, autoResumePoint(null, listOf(music), -1))
        assertEquals(null, autoResumePoint(null, emptyList(), 0))
    }

    @Test fun retainedCarSelectionSurvivesReorderButNotRemovalOrAmbiguity() {
        assertEquals(1, restoredBrowseIndex(listOf(8, 7), 0, 7))
        assertEquals(2, restoredBrowseIndex(listOf(7, 8, 7), 2, 7))
        assertEquals(null, restoredBrowseIndex(listOf(7, 8, 7), 1, 7))
        assertEquals(null, restoredBrowseIndex(listOf(8), 0, 7))
    }

    @Test fun failedSourceDoesNotDiscardOtherCarSections() = kotlinx.coroutines.runBlocking {
        val cached = carSection<String>({}) { error("missing cache") }
        val shows = carSection({ throw it }) { listOf("show") }
        assertEquals(listOf("resume", "show"), listOf("resume") + cached + shows)
    }

    @Test(expected = kotlinx.coroutines.CancellationException::class)
    fun cancelledBrowseIsNotReportedAsAnEmptyLibrary() {
        kotlinx.coroutines.runBlocking {
            carSection<String>({ throw AssertionError(it) }) { throw kotlinx.coroutines.CancellationException() }
        }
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
