package com.music.spotui.di

import org.junit.Assert.*
import org.junit.Test

class StorySelectionsTest {
    @Test fun failedPreviewCannotReplaceOrRenewTheMainRecording() {
        val state = StorySelections()
        var saved = "original"
        state.resolved(true, "signed-1", "preview") { saved = "preview" }
        state.resolved(true, "signed-2", "retry") { saved = "retry" }
        assertEquals("original", saved)
        assertEquals("preview", state.videoForRejectedUrl("signed-1"))
        assertEquals("retry", state.videoForRejectedUrl("signed-2"))
        assertNull(state.videoForRejectedUrl("unknown"))
        state.resolved(false, "signed-3", "selected") { saved = "selected" }
        assertEquals("selected", saved)
    }

    @Test fun mainAndStoryDoNotShareFinalWorkInEitherSearchMode() {
        val state = StorySelections()
        val keys = listOf(true, false).flatMap { fresh ->
            listOf(true, false).map { preview -> state.workKey("track", fresh, preview) }
        }
        assertEquals(4, keys.distinct().size)
        assertEquals("track", state.workKey("track", false, false))
        assertEquals("fresh:track", state.workKey("track", true, false))
    }
}
