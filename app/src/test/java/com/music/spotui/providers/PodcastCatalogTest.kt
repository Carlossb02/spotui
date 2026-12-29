package com.music.spotui.providers

import com.metrolist.innertube.models.*
import org.junit.Assert.*
import org.junit.Test

class PodcastCatalogTest {
    @Test fun requireShowTypeRegardlessOfTitle() {
        val ordinary = PlaylistItem("PLabc", "Podcast oficial", null, null, null, null, null, null)
        assertNull(PodcastProvider.itemToShow(ordinary))
        assertNull(PodcastProvider.itemToShow(ordinary.copy(id = "UCabc", isPodcast = true)))
        val show = PodcastItem("MPSPPLabc", "Historia de la musica", null, null, null, null, null)
        assertEquals("yt_podcast:MPSPPLabc", PodcastProvider.itemToShow(show)?.id)
        assertEquals("yt_podcast:MPSPPLabc", PodcastProvider.itemToShow(ordinary.copy(id = show.id))?.id)
    }

    @Test fun requireLinkedEpisodeWithRealVideoId() {
        val episode = EpisodeItem("abcdefghijk", "Episodio 1", null, thumbnail = "")
        assertNull(PodcastProvider.episodeParent(episode))
        assertNull(PodcastProvider.episodeParent(episode.copy(podcast = Album("Programa", "PLabc"))))
        val linked = episode.copy(podcast = Album(name = "Programa", id = "MPSPPLabc"))
        assertEquals("yt_podcast:MPSPPLabc", PodcastProvider.episodeParent(linked)?.id)
        assertNull(PodcastProvider.episodeParent(linked.copy(id = "bad")))
    }
}
