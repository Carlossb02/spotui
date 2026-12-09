package com.music.spotui.di

import com.music.spotui.di.RecordingMatcher.Candidate
import com.music.spotui.di.RecordingMatcher.Source
import com.music.spotui.di.RecordingMatcher.Track
import com.music.spotui.di.RecordingSearch.Shelf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class RecordingSearchTest {
    private val track = Track("Title", "Performers", "Album", 190, false)
    private val correct = Candidate("correct", "Title", listOf("Performers"), "Album", 190, false, Source.CATALOGUE)

    @Test fun overlapsMetadataAndCatalogueAndDoesNotWaitForVideoOnExactMatch() = runBlocking {
        val metadataStarted = CompletableDeferred<Unit>()
        val catalogueStarted = CompletableDeferred<Unit>()
        val videoStarted = CompletableDeferred<Unit>()
        val result = withTimeout(3_000) {
            RecordingSearch.find("Performers Title", true, false, emptySet(),
                loadTrack = {
                    metadataStarted.complete(Unit)
                    catalogueStarted.await()
                    track
                },
                search = { _, shelf ->
                    if (shelf == Shelf.SONGS) {
                        catalogueStarted.complete(Unit)
                        metadataStarted.await()
                        videoStarted.await()
                        listOf(correct)
                    } else {
                        videoStarted.complete(Unit)
                        awaitCancellation()
                    }
                })
        }
        assertEquals("correct", result.first().candidate.id)
    }

    @Test fun comparesAllSourcesAndSkipsTheUnavailableRecordingOnRetry() = runBlocking {
        val longer = correct.copy(id = "longer", album = "Compilation", duration = 208)
        val video = correct.copy(id = "video", album = null, source = Source.OFFICIAL_VIDEO)
        val result = RecordingSearch.find("Performers Title", true, true, setOf("correct"),
            loadTrack = { track },
            search = { query, shelf ->
                if (shelf == Shelf.VIDEOS) listOf(video)
                else if (query.startsWith("Title")) listOf(correct) else listOf(longer)
            })
        assertEquals(listOf("video", "longer"), result.map { it.candidate.id })
    }

    @Test fun recoversCatalogueAudioWhenAShortGuestCreditIsOnlyInTheTitle() = runBlocking {
        val target = Track("She Wolf (Falling to Pieces) (feat. Sia)", "David Guetta, Sia",
            "Nothing but the Beat 2.0", 222, false)
        val catalogue = Candidate("catalogue", "She Wolf (Falling to Pieces) (con Sia)", listOf("David Guetta"),
            "Nothing but the Beat Ultimate", 223, false, Source.CATALOGUE)
        val falseCredit = catalogue.copy(id = "different-guest", title = "She Wolf (Falling to Pieces) (con Sian)")
        val karaoke = catalogue.copy(id = "karaoke", title = "She Wolf (Falling to Pieces) (con Sia) - Karaoke")
        val expected = RecordingSearch.find("She Wolf David Guetta Sia", true, false, emptySet(),
            loadTrack = { target }, search = { _, _ -> listOf(falseCredit, karaoke, catalogue) })
        assertEquals(listOf("catalogue"), expected.map { it.candidate.id })
    }

    @Test fun triesAPlainTitleFirstSearchWhenAlbumAndDecoratedQueriesMiss() = runBlocking {
        val target = Track("Midas", "Skott", "Always Live For Always", 246, false)
        val audio = Candidate("catalogue", "Midas", listOf("Skott"), "Midas", 247, false, Source.CATALOGUE)
        val unrelated = audio.copy(id = "other", artists = listOf("Different artist"))
        val concert = audio.copy(id = "concert", album = "Live at the Theatre")
        val result = RecordingSearch.find("Skott Midas", false, false, emptySet(), hint = target,
            loadTrack = { target },
            search = { phrase, _ -> if (phrase == "Midas Skott") listOf(unrelated, concert, audio) else emptyList() })
        assertEquals(listOf("catalogue"), result.map { it.candidate.id })
    }

    @Test fun findsOfficialAudioForTheSameRecordingWhenTheCatalogueUploadIsUnavailable() = runBlocking {
        val target = Track("Midas", "Skott", "Midas", 247, false)
        val catalogue = Candidate("catalogue", "Midas", listOf("Skott"), "Midas", 247, false, Source.CATALOGUE)
        val audio = catalogue.copy(id = "official-audio", duration = 248, source = Source.OFFICIAL_VIDEO)
        val result = RecordingSearch.find("Midas Skott", true, true, setOf(catalogue.id),
            loadTrack = { target },
            search = { phrase, shelf ->
                if (shelf == Shelf.VIDEOS && phrase == "Midas Skott official audio") listOf(audio)
                else listOf(catalogue)
            },
            includeOfficialAudioVideos = true)
        assertEquals(listOf("official-audio"), result.map { it.candidate.id })
    }

    @Test fun doesNotSearchVideosWhenDisabled() = runBlocking {
        val shelves = mutableListOf<Shelf>()
        RecordingSearch.find("Performers Title", false, false, emptySet(),
            loadTrack = { track },
            search = { _, shelf -> shelves += shelf; emptyList() })
        assertEquals(listOf(Shelf.SONGS, Shelf.SONGS, Shelf.SONGS, Shelf.SONGS), shelves)
    }

    @Test fun usesAReleaseSpecificVideoQueryDuringMetadataLookup() = runBlocking {
        val videoStarted = CompletableDeferred<Unit>()
        val video = correct.copy(id = "video", album = null, source = Source.OFFICIAL_VIDEO)
        val result = withTimeout(3_000) {
            RecordingSearch.find("Performers Title", true, false, emptySet(), hint = track,
                loadTrack = { videoStarted.await(); track },
                search = { phrase, shelf ->
                    if (shelf == Shelf.VIDEOS && phrase == "Title Performers Album") {
                        videoStarted.complete(Unit)
                        listOf(video)
                    } else emptyList()
                })
        }
        assertEquals(listOf("video"), result.map { it.candidate.id })
    }

    @Test fun preparesLikelyAudioWhileWaitingWithoutSelectingAgainstStaleMetadata() = runBlocking {
        val prepared = CompletableDeferred<String>()
        val corrected = track.copy(artist = "Corrected performer")
        val correctedCandidate = correct.copy(id = "verified", artists = listOf(corrected.artist))
        val result = withTimeout(3_000) {
            RecordingSearch.find("Performers Title", false, false, emptySet(), hint = track,
                loadTrack = { prepared.await(); corrected },
                search = { query, _ -> if (query == "Performers Title") listOf(correct) else listOf(correctedCandidate) },
                onProvisional = { prepared.complete(it) })
        }
        assertEquals("correct", prepared.await())
        assertEquals("verified", result.first().candidate.id)
    }
}
