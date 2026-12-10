package com.music.spotui.di

import com.metrolist.innertube.YouTube
import com.metrolist.innertube.models.Album
import com.metrolist.innertube.models.Artist
import com.metrolist.innertube.models.SongItem
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OptimizedRecordingSelectorTest {
    private val metadata = SongPlayer.TrackMatchMetadata("Clear Sky", "The Aviators", "After the Storm")

    private fun registerTrack(query: String, explicit: Boolean = false) {
        SongPlayer.registerMetadata(listOf(query to metadata))
        SongPlayer.registerExplicit(listOf(query to explicit))
        SongPlayer.registerDuration(listOf(query to 180_000))
    }

    private fun candidate(
        id: String,
        title: String = metadata.title,
        duration: Int = 180,
        explicit: Boolean = false,
        type: String = "MUSIC_VIDEO_TYPE_ATV",
    ) = SongItem(
        id, title, listOf(Artist(metadata.artist, null)), Album(metadata.album, "release"),
        duration, type, thumbnail = "", explicit = explicit,
    )

    @Test fun matchingKeepsClassicCandidatesAndOrderForCatalogueAndVideoSearches() = runBlocking {
        val lookup = "test:selector-parity"
        val exact = candidate("exact", explicit = true)
        val alternateUpload = exact.copy(id = "duplicate-release")
        val extended = candidate("extended", "Clear Sky (Extended Mix)", 210, explicit = true)
        val karaoke = candidate("karaoke", "Clear Sky (Karaoke)", explicit = true)
        val clean = candidate("clean", "Clear Sky (Clean)")
        val officialVideo = candidate("official", explicit = true, type = "MUSIC_VIDEO_TYPE_OMV")
        registerTrack(lookup, explicit = true)

        val fixtures = listOf(
            listOf(exact, alternateUpload, extended, karaoke, clean) to listOf(officialVideo),
            listOf(extended, karaoke, clean) to listOf(officialVideo),
            emptyList<SongItem>() to emptyList(),
        )
        for (filter in listOf(YouTube.SearchFilter.FILTER_SONG, YouTube.SearchFilter.FILTER_VIDEO)) {
            for ((songs, videos) in fixtures) {
                for (excluded in listOf(emptySet(), setOf(exact.id))) {
                    suspend fun resolve(optimized: Boolean) = SongPlayer.resolveVideoCandidates(
                        lookup, filter, bypassCache = true, metadataLookup = { metadata },
                        excludedVideos = excluded, optimized = optimized, warmAudio = {},
                        search = { phrase, shelf ->
                            when {
                                shelf == YouTube.SearchFilter.FILTER_VIDEO -> videos
                                phrase.startsWith(metadata.artist) -> songs.take(1)
                                else -> songs
                            }
                        },
                    )
                    val classic = resolve(false)
                    assertEquals(classic, resolve(true))
                    assertTrue(classic.none { it in excluded || it == extended.id || it == karaoke.id || it == clean.id })
                    assertEquals(songs.isEmpty() && videos.isEmpty(), classic.isEmpty())
                }
            }
        }
    }

    @Test fun bothModesFindAPlayableRecordingAfterAnUnavailableSearch() = runBlocking {
        val lookup = "test:selector-recovery"
        val exact = candidate("verified")
        registerTrack(lookup)
        for (optimized in listOf(false, true)) {
            suspend fun resolve(hits: List<SongItem>) = SongPlayer.resolveVideoCandidates(
                lookup, bypassCache = true, metadataLookup = { metadata }, optimized = optimized,
                search = { _, _ -> hits },
            )

            assertTrue(resolve(emptyList()).isEmpty())
            assertEquals(listOf(exact.id), resolve(listOf(exact)))
        }
    }

    @Test fun refreshingTheSearchReplacesTheCachedCandidateList() = runBlocking {
        val query = "test:refresh-unplayable-shortlist"
        val filter = YouTube.SearchFilter.FILTER_SONG
        val stale = candidate("cached-unavailable")
        val fresh = candidate("fresh-recording")
        assertEquals(listOf(stale), SongPlayer.sharedYouTubeSearch(query, filter) { listOf(stale) })
        assertEquals(listOf(stale), SongPlayer.sharedYouTubeSearch(query, filter) { error("Expected cache hit") })
        assertEquals(listOf(fresh), SongPlayer.sharedYouTubeSearch(query, filter, refresh = true) { listOf(fresh) })
        assertEquals(listOf(fresh), SongPlayer.sharedYouTubeSearch(query, filter) { error("Expected refreshed hit") })
    }
}
