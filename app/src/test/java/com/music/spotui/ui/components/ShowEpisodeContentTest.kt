package com.music.spotui.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test

class ShowEpisodeContentTest {
    @Test fun resumeKeepsEpisodeIndicesAndNeverDuplicates() {
        assertEquals(listOf(2, 0, 1, 3), episodeDisplayOrder(4, 4, 2))
        assertEquals(listOf(3, 0, 1), episodeDisplayOrder(4, 2, 3))
        assertEquals(listOf(0, 1), episodeDisplayOrder(2, 5, -1))
        assertEquals(emptyList<Int>(), episodeDisplayOrder(0, 5, 0))
    }
}
