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

    @Test fun measuredMinutesReplaceTrackDurationsFrom2027() {
        val pages = AnnualWrapped(listOf(entry("2027-01-03", 18)), 2027, zone, 125000L).stories(emptyList())
        assertEquals("2", pages.single { it.title == "TIEMPO DE ESCUCHA" }.headline)
        assertFalse(AnnualWrapped(listOf(entry("2027-01-03")), 2027, zone).stories(emptyList())
            .any { it.title == "TIEMPO DE ESCUCHA" })
    }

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
        assertEquals(1, mixes.size)
        val pages = wrapped.stories(artists)
        assertEquals("two", pages.single { it.title == "TU MES MÁS MUSICAL" }.audio?.spotifyTrackId)
        assertEquals("one", pages.single { it.title == "TUS GÉNEROS" }.audio?.spotifyTrackId)
        assertEquals(listOf("Uno", "Dos"), pages.last().topSongs)
        val song = pages.single { it.title == "TU CANCIÓN N.º 1" }
        assertEquals("one", song.audio?.spotifyTrackId)
        assertTrue(song.caption.contains("dance"))
        val chart = pages.single { it.title == "TU N.º 1 MES A MES" }.trend
        assertEquals(12, chart.size)
        assertEquals(4, chart[2])
        assertEquals(3, chart[3])
    }

    @Test fun annualMixBalancesMonthsAndUsesTheRequestedYear() {
        val history = (1..100).map { i ->
            entry(if (i <= 95) "2027-01-01" else "2027-12-01", 101-i)
                .copy(url = "url$i", spotifyTrackId = "id$i", title = "Song $i")
        }
        val mixes = AnnualWrapped(history, 2027, zone).mixes(emptyList())
        val annual = mixes.single { it.name == "El 2027 en música" }.tracks
        assertEquals(60, annual.distinctBy { it.url }.size)
        assertEquals("Song 100", annual.last().title)
    }

    @Test fun storiesRotateRecordingsAndMixesKeepDistinctArtwork() {
        val history = (1..80).map { i ->
            entry(if (i <= 40) "2027-01-01" else "2027-12-01", 81-i)
                .copy(url = "url$i", spotifyTrackId = "id$i", title = "Song $i", image = "cover$i",
                    singer = "Artist " + (i % 6), album = "Album " + (i % 2))
        }
        val wrapped = AnnualWrapped(history, 2027, zone)
        val people = wrapped.portraitTargets.map { WrappedArtist(it.first, emptyList(), "photo" + it.first) }
        val pages = wrapped.stories(people)
        assertTrue(pages.mapNotNull { it.audio?.url }.distinct().size >= 8)
        assertEquals("url1", pages.single { it.title == "TU CANCIÓN N.º 1" }.audio?.url)
        assertTrue(pages.single { it.title == "TUS ARTISTAS" }.rows.all { it.image.startsWith("photo") })
        val art = wrapped.mixes(people).map { it.artwork }.filter(String::isNotBlank)
        assertTrue(art.size >= 2)
        assertEquals(art.size, art.distinct().size)
    }

    @Test fun calendarRespectsMonthlyWinnersAndBreaksStreaksAcrossGaps() {
        val history = listOf(entry("2026-01-03", 2), entry("2026-02-01", 4), entry("2026-03-01", 3),
            entry("2026-05-01", 20), entry("2026-04-04", 100).copy(url = "yt_ep:episode"),
            entry("2026-02-15", 9).copy(title = "Dos", singer = "Luis", url = "query2", spotifyTrackId = "two"))
        val pages = AnnualWrapped(history, 2026, zone).stories(emptyList())
        val calendar = pages.single { it.title == "TU CALENDARIO MUSICAL" }
        assertEquals(listOf("Enero","Febrero","Marzo","Mayo"), calendar.rows.map { it.title })
        assertTrue(calendar.rows[1].detail.startsWith("Dos"))
        val streak = pages.single { it.title == "TU RACHA MÁS LARGA" }
        assertEquals("3 meses", streak.headline)
        assertEquals(9, streak.trend.sum())
    }

    @Test fun noMusicNoStories() {
        assertTrue(AnnualWrapped(emptyList(), 2026, zone).stories(emptyList()).isEmpty())
    }
}
