package com.music.spotui.ui.screens

import com.music.spotui.data.entity.*
import com.music.spotui.data.preferences.*
import org.junit.Assert.*
import org.junit.Test

class WrappedSearchTest {
    private val song = SongsModel(1, "Volver", "", "José", "", "query", "track")
    private val artist = ArtistsModel("Volver a casa", "", "artist")

    @Test fun exactSongBeatsArtistPrefix() {
        val results = SearchResults(songs = listOf(song), artists = listOf(artist))
        assertEquals(SearchRow.Song(song), mixSearchResults(results, "volver").first())
        assertEquals(SearchRow.Song(song), mixSearchResults(results, "jose volver").first())
    }

    @Test fun topResultBreaksCategoryTies() {
        val results = SearchResults(songs = listOf(song), artists = listOf(artist.copy(name = song.title)),
            topIds = listOf("track"))
        assertEquals(SearchRow.Song(song), mixSearchResults(results, "volver").first())
    }

    @Test fun lyricMatchesAcrossLinesAndAccents() {
        assertTrue(containsLyricPhrase("Tú, que\n siempre vuelves", "tu que siempre"))
        assertFalse(containsLyricPhrase("Tú, que siempre vuelves", "tu que si"))
        val results = SearchResults(songs = listOf(song), artists = listOf(artist), lyricIds = setOf("track"))
        assertEquals(SearchRow.Song(song), mixSearchResults(results, "tu que siempre").first())
    }

    @Test fun recapAggregatesMonthsAndPreservesPlaybackMetadata() {
        val play = HistoryEntry(1L, 3, "Tema", "Artista", url = "query", spotifyTrackId = "id",
            explicit = true, durationMs = 120000, playCount = 2)
        val recap = ListeningHistoryStats(listOf(play, play.copy(ts = 100L),
            play.copy(url = "yt_ep:abc", playCount = 200)))
        assertEquals(4, recap.tracks.single().plays)
        assertEquals(8L, recap.musicMinutes)
        assertTrue(recap.tracks.single().latest.asSong().explicit)
    }
}
