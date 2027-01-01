package com.music.spotui.ui.components

import com.music.spotui.data.entity.SongsModel
import kotlin.random.Random
import kotlinx.coroutines.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CollectionStoryPolicyTest {
    @Test fun onlyFailedMusicMediaGetsAnOpeningClipOnTheFinalRetry() {
        assertTrue(!useOpeningClip(0, false, true))
        assertTrue(!useOpeningClip(1, false, true))
        assertTrue(!useOpeningClip(2, false, false))
        assertTrue(!useOpeningClip(2, true, true))
        assertTrue(useOpeningClip(2, false, true))
    }

    @Test fun stalledAndCancelledSharedLookupsAllowTheNextStoryToPlay() = runBlocking {
        assertEquals(null, resolveStoryContent(50) { awaitCancellation() })
        assertEquals(null, resolveStoryContent(1000) { throw CancellationException("preload stopped") })
        assertEquals("ready", resolveStoryContent(1000) { "ready" })
    }

    @Test fun leavingAStoryCancelsItsPendingLookup() = runBlocking {
        val started = CompletableDeferred<Unit>()
        var resumed = false
        val work = launch {
            resolveStoryContent(STORY_LOOKUP_MS) {
                started.complete(Unit)
                awaitCancellation()
            }
            resumed = true
        }
        started.await()
        work.cancelAndJoin()
        assertTrue(!resumed)
    }

    @Test fun artistCreditsKeepOrderAndDoNotShiftMissingIds() {
        assertEquals(listOf("One" to "a", "Two" to "", "Three" to "c"),
            songArtistCredits("One, Two, Three", "a,,c"))
        assertEquals(listOf("One, Jr." to "a"), songArtistCredits("One, Jr.", "a"))
        assertEquals(listOf("One" to "", "Two" to ""), songArtistCredits("One, Two", ""))
        assertTrue(songArtistCredits("", "").isEmpty())
    }
    @Test fun onlyNextClipIsRequestedEvenAcrossWraparound() {
        assertEquals(emptyList<Int>(), storyLookahead(0, 1))
        assertEquals(listOf(0), storyLookahead(1, 2))
        assertEquals(listOf(0), storyLookahead(4, 5))
        assertEquals(listOf(2), storyLookahead(Int.MAX_VALUE, 3))
    }

    @Test
    fun shuffledStoriesContainOnlyUniquePlayableCollectionItems() {
        val songs = (1..25).map { id -> SongsModel().copy(id = id, url = "track-$id") }
        val results = collectionStoryItems(songs + songs + SongsModel() + SongsModel().copy(url = "episode:web-only"), Random(52))
        assertEquals(songs.size, results.size)
        assertEquals(results.size, results.map { it.url }.toSet().size)
        assertTrue(results.all { it in songs })
        assertTrue(results != songs)
    }

    @Test
    fun clipStartsWithinAvailableMedia() {
        assertEquals(0L, storyStartPosition(9_000))
        assertEquals(0L, storyStartPosition(20_000))
        assertEquals(85_000L, storyStartPosition(200_000))
        assertEquals(3_585_000L, storyStartPosition(7_200_000))
    }
    @Test fun nonSeekableMusicStillPlaysAndPodcastTimingIsPreserved() {
        assertEquals(123000L, storyDuration(123000, 90000, false, false))
        assertEquals(90000L, storyDuration(-1, 90000, false, false))
        assertEquals(STORY_DURATION_MS, storyDuration(-1, -1, false, false))
        assertEquals(null, storyDuration(123000, 90000, false, true))
        assertEquals(123000L, storyDuration(123000, 90000, true, true))
    }
}
