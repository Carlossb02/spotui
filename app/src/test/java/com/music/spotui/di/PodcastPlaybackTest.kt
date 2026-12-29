package com.music.spotui.di

import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class PodcastPlaybackTest {
    private val key = "yt_ep:abc12345678|Title"

    @Test fun exactIdentityOnly() = runBlocking {
        val player = PodcastPlayback<String>(this, { 300L })
        for (invalid in listOf("yt_ep:short|title", "episode:spotify", "song", "yt_local:abc12345678")) {
            assertNull(player.resolve(invalid, "high", true) { error("unexpected lookup") })
            assertNull(PodcastPlayback.videoId(invalid))
        }
        assertEquals("abc12345678", player.resolve(key, "high", false) { it })
    }

    @Test fun activeEpisodeRetriesAfterFailureAndNeverCachesAMiss() = runBlocking {
        val player = PodcastPlayback<String>(this, { 300L })
        var calls = 0
        assertNull(player.resolve(key, "high", false) { calls++; null })
        assertEquals("abc12345678", player.resolve(key, "high", true) { id ->
            calls++
            if (calls == 2) throw java.io.IOException()
            id
        })
        assertEquals(3, calls)
    }

    @Test fun sameEpisodeSharesWorkButNotQualityOrExpiredUrls() = runBlocking {
        var clock = 0L
        val player = PodcastPlayback<String>(this, { 300L }, { clock })
        var calls = 0
        suspend fun play(query: String = key, tier: String = "high") =
            player.resolve(query, tier, false) { yield(); (++calls).toString() }
        val story = async { play() }
        val playback = async { play(key.substringBefore('|')) }
        assertEquals(story.await(), playback.await())
        assertEquals(1, calls)
        assertEquals("2", play(tier = "low"))
        player.invalidate(key) { it == "1" }
        assertEquals("2", play(tier = "low"))
        assertEquals("3", play())
        clock = 180_001L
        assertEquals("4", play())
        player.clear()
        assertEquals("5", play())
    }
}
