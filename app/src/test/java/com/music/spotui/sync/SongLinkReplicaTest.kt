package com.music.spotui.sync

import org.junit.Assert.*
import org.junit.Test

class SongLinkReplicaTest {
    @Test fun dailyTotalsExcludeOwnSyncedCopyAndRespectRemoteClear() {
        val obj = org.json.JSONObject().put("elapsed", org.json.JSONObject()
            .put("01mphone", 60000L).put("01mtablet", 32000L).put("01ptablet", 12000L))
        val offsets = DailyListening.offsetsForMonth("2027-01", obj, "phone")
        assertEquals(32000L, offsets["2027-01-01m"])
        assertEquals(12000L, offsets["2027-01-01p"])
        obj.put("reset", org.json.JSONObject().put("01mphone", 60000L).put("01mtablet", 32000L))
        val reset = DailyListening.offsetsForMonth("2027-01", obj, "phone")
        assertEquals(5000L, 65000L + reset.getValue("2027-01-01m"))
    }

    @Test fun durationSurvivesOlderReplicasWithoutDefeatingDeletes() {
        val timed = SongLinkReplica(edits = mapOf("spotify:one" to first.copy(durationMs = 181123)))
        assertEquals(timed, SongLinkReplica.parse(timed.json()))
        assertEquals(timed, automatic.merge(timed))
        assertEquals(timed, timed.merge(automatic))
        assertTrue(timed.merge(SongLinkReplica(clearedAt = 11)).edits.isEmpty())
        assertFalse(timed.json().toString().contains("cover"))
    }

    @Test fun timeUsesAudibleIntervalsAndLocalMidnight() {
        val clock = com.music.spotui.di.AudibleClock()
        assertEquals(0L, clock.sample(0, true))
        assertEquals(2400L, clock.sample(2400, false))
        assertEquals(0L, clock.sample(7200, true))
        assertEquals(1600L, clock.sample(8800, false))
        val zone = java.time.ZoneId.of("Europe/Madrid")
        val end = java.time.LocalDate.of(2027, 1, 1).atStartOfDay(zone).toInstant().toEpochMilli() + 1500
        assertEquals(listOf(2500L, 1500L), DailyListening.split(end, 4000, zone).values.toList())
    }

    private val first = SongLinkEdit("abcdefghijk", "Song", "Artist", false, 10, "tablet")
    private val automatic = SongLinkReplica(edits = mapOf("spotify:one" to first))

    @Test fun concurrentChangesToDifferentTracksArePreserved() {
        val edited = first.copy(videoId = "lmnopqrstuv", at = 11, actor = "phone", manual = true)
        val phone = SongLinkReplica(edits = mapOf("spotify:two" to edited))
        val merged = automatic.merge(phone)
        assertEquals(2, merged.edits.size)
        assertEquals(merged, phone.merge(automatic))
        assertEquals(merged, SongLinkReplica.parse(merged.json()))
    }

    @Test fun deletionAndClearSurviveAnOldDeviceComingBackOnline() {
        val deletion = SongLinkReplica(edits = mapOf("spotify:one" to first.copy(videoId = null, at = 11)))
        assertNull(deletion.merge(automatic).edits.getValue("spotify:one").videoId)
        assertNull(SongLinkReplica.parse(deletion.json()).edits.getValue("spotify:one").videoId)
        val reset = SongLinkReplica(clearedAt = 12)
        assertTrue(reset.merge(automatic).edits.isEmpty())
        assertTrue(automatic.merge(reset).edits.isEmpty())
        val newEntry = first.copy(at = 13)
        assertEquals(newEntry, reset.merge(SongLinkReplica(edits = mapOf("spotify:one" to newEntry))).edits["spotify:one"])
    }

    @Test fun simultaneousEditsHaveTheSameWinnerInBothMergeOrders() {
        val phone = SongLinkReplica(edits = mapOf("spotify:one" to first.copy(actor = "phone", videoId = "lmnopqrstuv")))
        assertEquals(automatic.merge(phone), phone.merge(automatic))
    }

    @Test fun songIdentityUsesSpotifyIdAndExcludesEpisodesAndFiles() {
        assertEquals(SharedSongLinks.key("A", "3n3Ppam7vgaVa1iaRUc9Lp"),
            SharedSongLinks.key("B", "spotify:track:3n3Ppam7vgaVa1iaRUc9Lp"))
        assertNull(SharedSongLinks.key("yt_ep:abcdefghijk", null))
        assertNull(SharedSongLinks.key("file:///song.mp3", null))
    }

    @Test fun theEditorAcceptsYouTubeLinksAndVideoIdsOnly() {
        assertEquals("abcdefghijk", SharedSongLinks.videoId("https://youtu.be/abcdefghijk"))
        assertEquals("abcdefghijk", SharedSongLinks.videoId("abcdefghijk"))
        assertNull(SharedSongLinks.videoId("https://example.com/youtube.com/watch?v=abcdefghijk"))
        assertNull(SharedSongLinks.videoId("https://youtube.com/playlist?list=whatever"))
    }
}
