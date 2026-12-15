package com.music.spotui.data.preferences

import java.time.*
import org.junit.Assert.*
import org.junit.Test

class AnnualWrappedTest {
    private val zone = ZoneId.of("Europe/Madrid")
    private fun entry(date: String, plays: Int = 1) = HistoryEntry(
        LocalDate.parse(date).atStartOfDay(zone).toInstant().toEpochMilli(), 1, "Uno", "Ana, Luis",
        url = "query", spotifyTrackId = "one", durationMs = 180000, playCount = plays
    )

    @Test fun decemberOnlyEveryYear() {
        for (year in 2026..2029) {
            assertNull(wrappedYear(LocalDate.of(year, 11, 30)))
            assertEquals(year, wrappedYear(LocalDate.of(year, 12, 1)))
            assertEquals(year, wrappedYear(LocalDate.of(year, 12, 31)))
            assertNull(wrappedYear(LocalDate.of(year + 1, 1, 1)))
        }
    }

    @Test fun monthlyCountersAreCombinedAndEpisodesAndOtherYearsExcluded() {
        val wrapped = AnnualWrapped(listOf(entry("2026-01-01", 4), entry("2026-03-01", 8),
            entry("2025-12-31", 100), entry("2026-04-02", 300).copy(url = "yt_ep:id")), 2026, zone)
        val pages = wrapped.stories(emptyList())
        assertEquals(1, wrapped.queue.size)
        assertTrue(pages.any { it.headline == "36" })
        assertTrue(pages.any { it.headline == "Marzo" })
        assertTrue(pages.any { it.caption.contains("12 veces") })
        assertFalse(pages.any { it.title == "TUS GÉNEROS" })
    }

    @Test fun genreRankingUsesAnnualCountsAndOnlyMatchedArtists() {
        val wrapped = AnnualWrapped(listOf(entry("2026-01-01", 7),
            entry("2026-02-01", 2).copy(singer = "Luis", spotifyTrackId = "two")), 2026, zone)
        val rows = wrapped.stories(listOf(WrappedArtist("ANA", listOf("Pop","pop"), ""),
            WrappedArtist("Luis", listOf("rock"), ""), WrappedArtist("Other", listOf("jazz"), "")))
            .single { it.title == "TUS GÉNEROS" }.rows
        assertEquals(listOf("pop","rock"), rows.map { it.title })
        assertEquals("7 veces", rows.first().detail)
    }

    @Test fun mixesUseDistinctRankedMusicWithoutSavingAnything() {
        val wrapped = AnnualWrapped(listOf(entry("2026-03-01", 4), entry("2026-04-01", 3),
            entry("2026-05-01", 5).copy(title = "Dos", singer = "Luis", url = "query2", spotifyTrackId = "two"),
            entry("2026-06-01", 200).copy(url = "yt_ep:xyz")), 2026, zone)
        val artists = listOf(WrappedArtist("Ana", listOf("dance"), ""))
        val mixes = wrapped.mixes(artists)
        assertEquals(listOf("Uno", "Dos"), mixes.first().tracks.map { it.title })
        assertEquals("Uno", mixes.single { it.name == "Tu año en dance" }.tracks.single().title)
        val pages = wrapped.stories(artists)
        val song = pages.single { it.title == "TU CANCIÓN N.º 1" }
        assertEquals("one", song.audio?.spotifyTrackId)
        assertTrue(song.caption.contains("dance"))
        val chart = pages.single { it.title == "TU N.º 1 MES A MES" }.trend
        assertEquals(12, chart.size)
        assertEquals(4, chart[2])
        assertEquals(3, chart[3])
    }

    @Test fun noMusicNoStories() {
        assertTrue(AnnualWrapped(emptyList(), 2026, zone).stories(emptyList()).isEmpty())
    }
}
