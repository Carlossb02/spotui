package com.music.spotui.di

import com.music.spotui.di.RecordingMatcher.Candidate
import com.music.spotui.di.RecordingMatcher.Source
import com.music.spotui.di.RecordingMatcher.Track
import org.junit.Assert.*
import org.junit.Test

class RecordingMatcherTest {
    private fun candidate(
        id: String,
        title: String,
        artist: String,
        duration: Int,
        album: String? = null,
        explicit: Boolean = false,
        source: Source = Source.CATALOGUE,
    ) = Candidate(id, title, artist.split(", "), album, duration, explicit, source)

    @Test fun preservesKnownCorrectRecordingsFromTheClassicSelector() {
        val cases = listOf(
            Triple(
                Track("Wildcard (feat. Sidnie Tipton)", "KSHMR, Sidnie Tipton", "Wildcard (feat. Sidnie Tipton)", 189, false),
                listOf(
                    candidate("dpBsaT1RX70", "Wildcard (feat. Sidnie Tipton)", "KSHMR, Sidnie Tipton", 205, "The Lion Across The Field EP"),
                    candidate("ux9vr4xfWj4", "KSHMR - Wildcard (con Sidnie Tipton) [Official Music Video]", "KSHMR", 189, source = Source.OFFICIAL_VIDEO),
                ),
                "ux9vr4xfWj4",
            ),
            Triple(
                Track("Tu Peor Error", "La 5ª Estación", "El Mundo Se Equivoca", 167, false),
                listOf(
                    candidate("karaoke", "Tu Peor Error (Versión Karaoke)", "La 5ª Estación", 167),
                    candidate("mYaypm68qAc", "La 5a estación - Tu peor error", "La Quinta Estación", 165, source = Source.OFFICIAL_VIDEO),
                    candidate("BHoAQk_5smc", "Tu Peor Error", "La 5a Estación", 168, "El Mundo Se Equivoca"),
                ),
                "BHoAQk_5smc",
            ),
            Triple(
                Track("Hotline Bling", "Drake", "Views", 267, false),
                listOf(
                    candidate("yR2R0N-YWmE", "Drake - Hotline Bling", "Drake", 267, source = Source.OFFICIAL_VIDEO),
                    candidate("zt6aRKpf9T4", "Drake - Hotline Bling (Official Audio)", "Drake Media", 268, source = Source.OTHER),
                    candidate("B74qe52Vd0U", "Drake - Hotline Bling", "Drake Vibes", 268, source = Source.OTHER),
                    candidate("uxpDa-c-4Mc", "Drake - Hotline Bling (Official Video)", "Drake", 296, source = Source.OFFICIAL_VIDEO),
                ),
                "B74qe52Vd0U",
            ),
            Triple(
                Track("Money Money", "Dance Fruits Music, Roxen, DMNDS", "Money Money", 150, true),
                listOf(
                    candidate("qRnRlYbw-n8", "Money Money (Entended Mix)", "Dance Fruits Music, Roxen, DMNDS", 226),
                    candidate("hpxXgF00waI", "Money Money", "Dance Fruits Music, Roxen, DMNDS", 150, source = Source.OFFICIAL_VIDEO),
                    candidate("IO1G2izkjeA", "Money Money", "Roxen, DMNDS, Strange Fruits Music", 150, "Money Money", true),
                ),
                "IO1G2izkjeA",
            ),
        )
        cases.forEach { (track, candidates, expected) ->
            val ranked = RecordingMatcher.rank(track, candidates)
            val playable = ranked.firstOrNull {
                val resolvedTitle = if (it.candidate.id == "yR2R0N-YWmE") "Drake - Hotline Bling (Explicit)"
                    else it.candidate.title
                !RecordingMatcher.rejectsPlaybackTitle(track, resolvedTitle)
            }
            assertEquals(track.title, expected, playable?.candidate?.id)
        }
    }

    @Test fun keepsLiteralTitleAndArtistNames() {
        val track = Track("Dancing with Myself", "Simon & Garfunkel", "Album", 200, false)
        val unrelated = candidate("unrelated", "Dancing", "Simon", 200, "Album")
        val exact = candidate("exact", "Simon & Garfunkel - Dancing with Myself", "Simon & Garfunkel", 200, "Album")
        assertEquals("exact", RecordingMatcher.rank(track, listOf(unrelated, exact)).single().candidate.id)
    }

    @Test fun prioritizesExplicitAudioAndRejectsCleanOrUnrequestedVersions() {
        val track = Track("A Different Night", "Artist", "Lights", 180, true)
        val versions = listOf(
            candidate("long", "A Different Night Entended Mix", "Artist", 181, "Lights"),
            candidate("karaoke", "A Different Night", "Artist, Studio Karaoke", 180, "Lights"),
            candidate("instrumental", "A Different Night (No Vocals)", "Artist", 180, "Lights"),
            candidate("clean", "A Different Night (Clean)", "Artist", 180, "Lights"),
            candidate("unknown", "A Different Night", "Artist", 180, "Lights"),
            candidate("explicit", "A Different Night", "Artist", 180, "Lights", explicit = true),
        )
        assertEquals(listOf("explicit", "unknown"), RecordingMatcher.rank(track, versions).map { it.candidate.id })
        assertTrue(RecordingMatcher.rejectsPlaybackTitle(track, "Artist - A Different Night - Extended Mix"))
    }

    @Test fun selectsRequestedVersionIncludingTheCorrectRemixer() {
        val track = Track("Song - Blue Remix", "Artist", "Remixes", 196, false)
        val results = listOf(
            candidate("red", "Song (Red Remix)", "Artist", 196, "Remixes"),
            candidate("original", "Song", "Artist", 196, "Remixes"),
            candidate("blue", "Song [Blue Remix]", "Artist", 196, "Remixes"),
        )
        assertEquals(listOf("blue"), RecordingMatcher.rank(track, results).map { it.candidate.id })
    }

    @Test fun catalogueDurationsAccountForOneSecondOfRoundingAcrossReleases() {
        val track = Track("Title", "Performers", "Album (Deluxe)", 233, false)
        val single = candidate("single", "Title", "Performers", 234, "Title")
        val match = RecordingMatcher.rank(track, listOf(single)).single()
        assertTrue(match.exact)
    }

    @Test fun doesNotUseALongerVideoWhenTheOriginalRecordingCannotOpen() {
        val track = Track("Hotline Bling", "Drake", "Views", 267, false)
        val albumAudio = candidate("album", "Hotline Bling", "Drake", 267, "Views")
        val lengthyVideo = candidate("video", "Drake - Hotline Bling (Official Video)",
            "Drake", 295, source = Source.OFFICIAL_VIDEO)
        assertEquals(listOf("album"), RecordingMatcher.rank(track, listOf(lengthyVideo, albumAudio))
            .map { it.candidate.id })
        assertTrue(RecordingMatcher.rank(track, listOf(lengthyVideo)).isEmpty())
        assertFalse(RecordingMatcher.compatibleAudioDuration(track.duration, 295))
        assertTrue(RecordingMatcher.compatibleAudioDuration(track.duration, 268))
    }

    @Test fun uploaderNameAloneDoesNotEstablishArtistIdentity() {
        val track = Track("Title", "Performer", "Album", 190, false)
        val uncredited = candidate("uncredited", "Title", "Performer Archive", 190, source = Source.OTHER)
        val creditedLong = candidate("long", "Performer - Title", "Performer Archive", 198, source = Source.OTHER)
        assertTrue(RecordingMatcher.rank(track, listOf(uncredited, creditedLong)).isEmpty())
    }
}
