package com.music.spotui.providers

import com.metrolist.innertube.YouTube
import com.metrolist.innertube.models.*
import com.metrolist.innertube.pages.SearchPage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class PodcastCatalogTest {
    @Test fun feedKeysOnlyAcceptTypedIdentifiers() {
        assertNull(PodcastDescriptions.feedKey(null, "PL1234&other=unsafe"))
        assertEquals("playlist_id=PLabcdefghij", PodcastDescriptions.feedKey(null, "PLabcdefghij"))
    }

    @Test fun episodeCannotAppearAsSong() {
        for (url in listOf("yt_ep:abcd|title", "episode:123", "spotify:episode:abc", "https://open.spotify.com/episode/abc"))
            assertTrue(com.music.spotui.ui.screens.isSearchEpisode(url, ""))
        assertFalse(com.music.spotui.ui.screens.isSearchEpisode("spotify:track:abc", "abc"))
    }

    @Test fun missingShowRecoveredFromFeaturedCardOnly() = runBlocking {
        val title = "Bestias con Beatriz de Vicente"
        val card = requireNotNull(SearchPage.podcastCard(BrowseEndpoint("MPSPPLabc"), title, "Podimo", null))
        assertNull(SearchPage.podcastCard(BrowseEndpoint("UCabc"), title, "Podimo", null))
        assertNull(SearchPage.podcastCard(BrowseEndpoint("PLabc"), title, "Podimo", null))
        val playlist = PlaylistItem("PLabc", title, null, null, null, null, null, null)
        val results = PodcastProvider.catalogPages("Bestias") { filter ->
            if (filter.value.isEmpty()) listOf(playlist, card) else emptyList()
        }
        assertEquals(title, PodcastProvider.itemToShow(results.flatten().single())?.name)
        assertEquals("yt_podcast:MPSPPLabc", PodcastProvider.itemToShow(playlist.copy(isPodcast = true))?.id)
    }

    @Test fun matchingShowNeedsNoExtraSearch() = runBlocking {
        val show = PodcastItem("MPSPPLabc", "Bestias con Beatriz de Vicente", null, null, null, null, null)
        val results = PodcastProvider.catalogPages("Bestias") { filter ->
            when (filter) {
                YouTube.SearchFilter.FILTER_PODCAST -> listOf(show)
                YouTube.SearchFilter.FILTER_EPISODE -> error("matched show must not request episodes")
                else -> error("unnecessary search")
            }
        }
        assertEquals(show, results.flatten().single())
    }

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
