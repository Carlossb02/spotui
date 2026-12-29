package com.metrolist.innertube

import com.metrolist.innertube.models.YouTubeClient
import com.metrolist.innertube.models.YouTubeClient.Companion.WEB_REMIX
import com.metrolist.innertube.models.YouTubeLocale
import com.metrolist.innertube.models.EpisodeItem
import com.metrolist.innertube.models.PodcastItem
import com.metrolist.innertube.models.getContinuation
import com.metrolist.innertube.models.getItems
import com.metrolist.innertube.models.response.PlayerResponse
import com.metrolist.innertube.models.response.SearchResponse
import com.metrolist.innertube.pages.SearchPage
import com.metrolist.innertube.pages.SearchResult
import io.ktor.client.call.body
import io.ktor.client.statement.bodyAsText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.Proxy

/**
 * Parse useful data with [InnerTube] sending requests.
 * Modified from [ViMusic](https://github.com/vfsfitvnm/ViMusic).
 *
 * Trimmed for spotui: only the pieces the app uses survive — track search
 * (to match a Spotify track to a YouTube video), the player endpoint (to
 * resolve the audio stream) and the NewPipe fallback deobfuscation.
 */
object YouTube {
    class SearchRefused(val status: Int, val retryAfter: String?, val html: Boolean = false, val reason: String? = null) :
        java.io.IOException("YouTube search HTTP " + status)

    private val innerTube = InnerTube()
    private val sessionRevision = java.util.concurrent.atomic.AtomicLong()
    val searchSession: Long get() = sessionRevision.get()

    var locale: YouTubeLocale
        get() = innerTube.locale
        set(value) {
            if (innerTube.locale != value) {
                innerTube.locale = value
                sessionRevision.incrementAndGet()
            }
        }
    var visitorData: String?
        get() = innerTube.visitorData
        set(value) {
            if (innerTube.visitorData != value) {
                innerTube.visitorData = value
                sessionRevision.incrementAndGet()
            }
        }
    var dataSyncId: String?
        get() = innerTube.dataSyncId
        set(value) {
            if (innerTube.dataSyncId != value) {
                innerTube.dataSyncId = value
                sessionRevision.incrementAndGet()
            }
        }
    var cookie: String?
        get() = innerTube.cookie
        set(value) {
            if (innerTube.cookie != value) {
                innerTube.cookie = value
                sessionRevision.incrementAndGet()
            }
        }
    var proxy: Proxy?
        get() = innerTube.proxy
        set(value) {
            if (innerTube.proxy != value) {
                innerTube.proxy = value
                sessionRevision.incrementAndGet()
            }
        }
    var proxyAuth: String?
        get() = innerTube.proxyAuth
        set(value) {
            if (innerTube.proxyAuth != value) {
                innerTube.proxyAuth = value
                sessionRevision.incrementAndGet()
            }
        }
    var useLoginForBrowse: Boolean
        get() = innerTube.useLoginForBrowse
        set(value) {
            if (innerTube.useLoginForBrowse != value) {
                innerTube.useLoginForBrowse = value
                sessionRevision.incrementAndGet()
            }
        }

    val musicGeneration get() = innerTube.searchGeneration
    fun retireSearch(expected: Long) = innerTube.renewMusicTransport(expected)

    fun transportReport() = innerTube.transportReport()

    fun renewPlayerTransport() = innerTube.renewPlayerTransport()

    fun renewMusicSearch(clearResults: Boolean) {
        innerTube.renewMusicTransport()
        if (clearResults) sessionRevision.incrementAndGet()
    }

    suspend fun search(query: String, filter: SearchFilter, musicPlayback: Boolean = false, podcastCatalog: Boolean = false): Result<SearchResult> = runCatching {
        val http = try {
            if (musicPlayback) innerTube.musicSearch(WEB_REMIX, query, filter.value)
            else innerTube.search(WEB_REMIX, query, filter.value)
        } catch (failure: io.ktor.client.plugins.ResponseException) {
            val status = failure.response.status.value
            if (status in listOf(403, 429, 503)) {
                // Keep structured error codes only. No raw HTML, account data or URLs in diagnostics.
                val reason = runCatching {
                    val error = Json.parseToJsonElement(failure.response.bodyAsText())
                        .jsonObject["error"]?.jsonObject
                    val code = Regex("[A-Za-z][A-Za-z0-9_]{1,63}")
                    listOf("errors", "details").firstNotNullOfOrNull { field ->
                        error?.get(field)?.jsonArray?.firstOrNull()?.jsonObject?.get("reason")
                            ?.jsonPrimitive?.contentOrNull?.takeIf(code::matches)
                    } ?: error?.get("status")?.jsonPrimitive?.contentOrNull?.takeIf(code::matches)
                }.getOrNull()
                throw SearchRefused(status, failure.response.headers["Retry-After"], reason = reason)
            }
            throw failure
        }
        if (http.headers["Content-Type"]?.startsWith("text/html", ignoreCase = true) == true) {
            http.bodyAsText()
            throw SearchRefused(http.status.value, http.headers["Retry-After"], html = true)
        }
        val response = http.body<SearchResponse>()
        val contents = response.contents?.tabbedSearchResultsRenderer?.tabs?.firstOrNull()
            ?.tabRenderer?.content?.sectionListRenderer?.contents.orEmpty()

        val items = mutableListOf<com.metrolist.innertube.models.YTItem>()
        for (sec in contents) {
            val podcasts = podcastCatalog || filter == SearchFilter.FILTER_PODCAST || filter == SearchFilter.FILTER_EPISODE
            if (podcasts) items.addAll(SearchPage.podcastCards(sec))
            sec.musicShelfRenderer?.contents?.getItems()?.mapNotNull { SearchPage.toYTItem(it, podcasts) }?.let { items.addAll(it) }
        }

        SearchResult(
            items = items.distinctBy { it.id },
            continuation = contents.mapNotNull { it.musicShelfRenderer }.firstOrNull { it.continuations != null }
                ?.continuations?.getContinuation()
        )
    }

    suspend fun searchContinuation(continuation: String): Result<SearchResult> = runCatching {
        val response = innerTube.search(WEB_REMIX, continuation = continuation).body<SearchResponse>()
        val items = response.continuationContents?.musicShelfContinuation?.contents
            ?.mapNotNull {
                SearchPage.toYTItem(it.musicResponsiveListItemRenderer)
            } ?: emptyList()
        SearchResult(
            items = items,
            continuation = if (items.isEmpty()) null else response.continuationContents?.musicShelfContinuation?.continuations?.getContinuation()
        )
    }

    suspend fun player(videoId: String, playlistId: String? = null, client: YouTubeClient, signatureTimestamp: Int? = null, poToken: String? = null): Result<PlayerResponse> = runCatching {
        innerTube.player(client, videoId, playlistId, signatureTimestamp, poToken).body<PlayerResponse>()
    }

    suspend fun visitorData(): Result<String> = runCatching {
        Json.parseToJsonElement(innerTube.getSwJsData().bodyAsText().substring(5))
            .jsonArray[0]
            .jsonArray[2]
            .jsonArray.first {
                (it as? JsonPrimitive)?.contentOrNull?.let { candidate ->
                    VISITOR_DATA_REGEX.containsMatchIn(candidate)
                } ?: false
            }
            .jsonPrimitive.content
    }

    suspend fun podcast(browseId: String): Result<PodcastPage> = runCatching {
        val searchResult = search(browseId, SearchFilter("")).getOrNull()
        val podcastItem = searchResult?.items?.firstOrNull { it is PodcastItem } as? PodcastItem
            ?: PodcastItem(id = browseId, title = "Podcast", author = null, episodeCountText = null, thumbnail = null, playEndpoint = null, shuffleEndpoint = null)
        val episodes = searchResult?.items?.filterIsInstance<EpisodeItem>().orEmpty()
        PodcastPage(podcast = podcastItem, episodes = episodes)
    }

    @JvmInline
    value class SearchFilter(val value: String) {
        companion object {
            val FILTER_SONG = SearchFilter("EgWKAQIIAWoKEAkQBRAKEAMQBA%3D%3D")
            val FILTER_VIDEO = SearchFilter("EgWKAQIQAWoKEAkQChAFEAMQBA%3D%3D")
            val FILTER_PODCAST = SearchFilter("EgWKAQJQAWoMEA4QChADEAQQCRAF")
            val FILTER_EPISODE = SearchFilter("EgWKAQJIAWoMEA4QChADEAQQCRAF")
        }
    }

data class PodcastPage(
    val podcast: PodcastItem,
    val episodes: List<EpisodeItem>
)

    private val VISITOR_DATA_REGEX = Regex("^Cg[t|s]")

    fun getNewPipeStreamUrls(videoId: String): List<Pair<Int, String>> {
        return NewPipeExtractor.newPipePlayer(videoId)
    }

    suspend fun newPipePlayer(
        videoId: String,
        tempRes: PlayerResponse,
        preloadedStreams: List<Pair<Int, String>>? = null,
    ): PlayerResponse? {
        if (tempRes.playabilityStatus.status != "OK") {
            return null
        }

        // Do not use single-itag NewPipe URL replacement for multi-language videos,
        // as all audio tracks share the same itags (e.g. 251) and replacing by itag alone
        // overwrites Spanish/original audio tracks with default/Arabic URLs.
        val trackedAudioCount = tempRes.streamingData?.adaptiveFormats.orEmpty()
            .filter { it.isAudio && it.audioTrack != null }
            .mapNotNull { it.audioTrack?.id }
            .distinct().size
        if (trackedAudioCount > 1) {
            return null
        }

        val streamsList = preloadedStreams ?: getNewPipeStreamUrls(videoId)
        if (streamsList.isEmpty()) return null

        val decodedSigResponse = tempRes.copy(
            streamingData = tempRes.streamingData?.copy(
                formats = tempRes.streamingData.formats?.map { format ->
                    format.copy(
                        url = streamsList.find { it.first == format.itag }?.second ?: format.url,
                    )
                },
                adaptiveFormats = tempRes.streamingData.adaptiveFormats.map { adaptiveFormat ->
                    adaptiveFormat.copy(
                        url = streamsList.find { it.first == adaptiveFormat.itag }?.second ?: adaptiveFormat.url,
                    )
                },
            ),
        )

        val urlList = (
            decodedSigResponse.streamingData?.adaptiveFormats?.mapNotNull { it.url }?.toMutableList() ?: mutableListOf()
        ).apply {
            decodedSigResponse.streamingData?.formats?.mapNotNull { it.url }?.let { addAll(it) }
        }

        return if (urlList.isNotEmpty()) {
            decodedSigResponse
        } else {
            null
        }
    }
}
