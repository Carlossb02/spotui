package com.music.spotui.sync

import org.junit.Assert.*
import org.junit.Test

class SongLinkReplicaTest {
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
