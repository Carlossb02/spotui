package com.music.spotui.di

import com.metrolist.innertube.YouTube
import com.metrolist.innertube.models.Album
import com.metrolist.innertube.models.Artist
import com.metrolist.innertube.models.SongItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @Test fun audioCanStartPreparingBeforeMetadataWithoutCommittingToTheSeed() = runBlocking {
        withTimeout(3_000) {
            val query = "test:selector-overlap"
            val seed = candidate("seed")
            val verified = candidate("verified", title = "Rain")
            fun search(phrase: String) = if ("Rain" in phrase) listOf(verified) else listOf(seed)
            val prepared = CompletableDeferred<String>()
            val exactMetadata = CompletableDeferred<SongPlayer.TrackMatchMetadata>()
            registerTrack(query)
            val resolution = async {
                SongPlayer.resolveVideoCandidates(
                    query, bypassCache = true, metadataLookup = { exactMetadata.await() },
                    warmAudio = { prepared.complete(it) }, optimized = true,
                    search = { phrase, _ -> search(phrase) },
                )
            }
            assertEquals(seed.id, prepared.await())
            assertFalse(resolution.isCompleted)
            val corrected = metadata.copy(title = "Rain")
            SongPlayer.registerMetadata(listOf(query to corrected))
            exactMetadata.complete(corrected)
            val ids = resolution.await()
            val classic = SongPlayer.resolveVideoCandidates(
                query, bypassCache = true, metadataLookup = { corrected }, search = { phrase, _ -> search(phrase) },
            )
            assertEquals(classic, ids)
            assertEquals(listOf(verified.id), ids)
        }
    }
}
