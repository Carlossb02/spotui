package com.metrolist.innertube

import com.metrolist.innertube.models.Context
import com.metrolist.innertube.models.YouTubeClient
import com.metrolist.innertube.models.YouTubeLocale
import com.metrolist.innertube.models.body.*
import com.metrolist.innertube.utils.parseCookieString
import com.metrolist.innertube.utils.sha1
import io.ktor.client.*
import io.ktor.client.call.body
import io.ktor.client.engine.okhttp.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.compression.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import java.net.Proxy
import java.io.IOException
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.*
import kotlin.io.encoding.Base64
import timber.log.Timber
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Provide access to InnerTube endpoints.
 * For making HTTP requests, not parsing response.
 */
@OptIn(ExperimentalEncodingApi::class)
class InnerTube {
    private val connections = okhttp3.ConnectionPool(10, 5, java.util.concurrent.TimeUnit.MINUTES)
    private var httpClient = createClient()

    // Audio extraction, podcasts and artwork must not exhaust the music search
    // dispatcher's per-host slots. Rotate only this transport, never login data.
    private var musicClient: HttpClient? = null
    @Synchronized private fun musicTransport(): HttpClient =
        musicClient ?: createClient(okhttp3.ConnectionPool(2, 2, java.util.concurrent.TimeUnit.MINUTES))
            .also { musicClient = it }

    private val searchRotations = java.util.concurrent.atomic.AtomicLong()
    internal val searchGeneration get() = searchRotations.get()
    private val connectionsOpened = java.util.concurrent.atomic.AtomicLong()
    private val searchGate = kotlinx.coroutines.sync.Mutex()
    private var lastSearchStart: Long? = null

    // Pace actual requests including internal retries, without discarding queries.
    private suspend fun awaitSearchSlot() {
        searchGate.lock()
        try {
            lastSearchStart?.let { delay((100L - (System.nanoTime() - it) / 1_000_000L).coerceAtLeast(0L)) }
            lastSearchStart = System.nanoTime()
        } finally {
            searchGate.unlock()
        }
    }

    private val playerAttempts = java.util.concurrent.atomic.AtomicLong()
    private val searchAttempts = java.util.concurrent.atomic.AtomicLong()
    private val rotations = java.util.concurrent.atomic.AtomicLong()
    internal fun transportReport() = "Intentos HTTP · búsqueda: " + searchAttempts.get() +
        " · player: " + playerAttempts.get() + " · renovaciones de player: " + rotations.get() +
        " · conexiones nuevas confirmadas: " + connectionsOpened.get()

    private var playerClient: HttpClient? = null
    private var lastRotation: Long? = null
    @Synchronized private fun playerTransport(): HttpClient =
        playerClient ?: createClient(okhttp3.ConnectionPool(2, 2, java.util.concurrent.TimeUnit.MINUTES))
            .also { playerClient = it }

    @Synchronized internal fun renewPlayerTransport(force: Boolean = false) {
        val now = System.nanoTime()
        if (!force && lastRotation?.let { now - it < 5_000_000_000L } == true) return
        val old = playerClient ?: return
        playerClient = null
        rotations.incrementAndGet()
        lastRotation = now
        old.close()
    }

    // Only the request that failed on the live generation may retire it.
    // A concurrent preload failing later must not close its replacement.
    private suspend fun <T> onTransport(player: Boolean, request: suspend (HttpClient) -> T): T {
        val used = if (player) playerTransport() else musicTransport()
        try {
            if (player) playerAttempts.incrementAndGet() else searchAttempts.incrementAndGet()
            return request(used)
        } catch (failure: IOException) {
            currentCoroutineContext().ensureActive()
            if (failure !is java.net.UnknownHostException && failure !is javax.net.ssl.SSLException) {
                synchronized(this) {
                    if (player && used === playerClient) renewPlayerTransport(force = true)
                    if (!player && used === musicClient) renewMusicTransport()
                }
            }
            throw failure
        }
    }

    internal fun renewMusicTransport(expected: Long? = null): Boolean {
        val old = synchronized(this) {
            if (expected != null && expected != searchGeneration) return false
            val current = musicClient ?: return false
            searchRotations.incrementAndGet()
            musicClient = null
            current
        }
        // Ktor drains requests already in progress.
        old.close()
        return true
    }

    var locale = YouTubeLocale(
        gl = if (Locale.getDefault().country.isNotBlank()) Locale.getDefault().country else "ES",
        hl = if (Locale.getDefault().language.isNotBlank()) Locale.getDefault().language else "es"
    )
    var visitorData: String? = null
    var dataSyncId: String? = null
    var cookie: String? = null
        set(value) {
            field = value
            cookieMap = if (value == null) emptyMap() else parseCookieString(value)
        }
    private var cookieMap = emptyMap<String, String>()

    var proxy: Proxy? = null
        set(value) {
            field = value
            httpClient.close()
            httpClient = createClient()
            renewMusicTransport()
            renewPlayerTransport(force = true)
        }
    
    var proxyAuth: String? = null

    var useLoginForBrowse: Boolean = false

    @OptIn(ExperimentalSerializationApi::class)
    private fun createClient(searchPool: okhttp3.ConnectionPool? = null) = HttpClient(OkHttp) {
        expectSuccess = true

        install(ContentNegotiation) {
            json(Json {
                ignoreUnknownKeys = true
                explicitNulls = false
                encodeDefaults = true
            })
        }

        install(ContentEncoding) {
            gzip(0.9F)
            deflate(0.8F)
        }

        // Enhanced network configuration for better performance
        engine {
            config {
                // Connection pool settings for better connection reuse
                connectionPool(searchPool ?: connections)
                if (searchPool != null) {
                    dispatcher(okhttp3.Dispatcher())
                    eventListener(object : okhttp3.EventListener() {
                        override fun connectEnd(call: okhttp3.Call, inetSocketAddress: java.net.InetSocketAddress,
                            proxy: java.net.Proxy, protocol: okhttp3.Protocol?) {
                            connectionsOpened.incrementAndGet()
                        }
                    })
                }
                
                // Timeout configurations
                connectTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
                readTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
                writeTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
                
                // Enable HTTP/2 for better performance
                protocols(listOf(okhttp3.Protocol.HTTP_2, okhttp3.Protocol.HTTP_1_1))
                
                // Retry on connection failure
                retryOnConnectionFailure(true)
                
                // Cache configuration for better performance
                // Search is POST-only. Never open the shared disk cache twice.
                if (searchPool == null) cache(
                    okhttp3.Cache(
                        directory = java.io.File(System.getProperty("java.io.tmpdir"), "http_cache"),
                        maxSize = 50L * 1024L * 1024L // 50 MB
                    )
                )
                
                // Apply proxy configuration
                this@InnerTube.proxy?.let { proxyConfig ->
                    proxy(proxyConfig)
                }
                
                // Apply proxy authentication
                this@InnerTube.proxyAuth?.let { auth ->
                    proxyAuthenticator { _, response ->
                        response.request.newBuilder()
                            .header("Proxy-Authorization", auth)
                            .build()
                    }
                }
            }
        }

        // Request timeout configuration
        install(HttpTimeout) {
            requestTimeoutMillis = 60000
            connectTimeoutMillis = 30000
            socketTimeoutMillis = 60000
        }

        defaultRequest {
            url(YouTubeClient.API_URL_YOUTUBE_MUSIC)
            header("Accept", "application/json")
            // Use the user's locale instead of hardcoding en-US so region-specific
            // catalogs and language-matched recommendations are returned.
            header("Accept-Language", "${locale.hl},${locale.gl};q=0.9,en;q=0.8")
            header("Cache-Control", "no-cache")
        }
    }

    private fun HttpRequestBuilder.ytClient(client: YouTubeClient, setLogin: Boolean = false) {
        contentType(ContentType.Application.Json)
        headers {
            append("X-Goog-Api-Format-Version", "1")
            append("X-YouTube-Client-Name", client.clientId /* Not a typo. The Client-Name header does contain the client id. */)
            append("X-YouTube-Client-Version", client.clientVersion)
            append("X-Origin", YouTubeClient.ORIGIN_YOUTUBE_MUSIC)
            append("Referer", YouTubeClient.REFERER_YOUTUBE_MUSIC)
            visitorData?.let { append("X-Goog-Visitor-Id", it) }
            if (setLogin && client.loginSupported) {
                cookie?.let { cookie ->
                    append("cookie", cookie)
                    if ("SAPISID" !in cookieMap) return@let
                    val currentTime = System.currentTimeMillis() / 1000
                    val sapisidHash = sha1("$currentTime ${cookieMap["SAPISID"]} ${YouTubeClient.ORIGIN_YOUTUBE_MUSIC}")
                    append("Authorization", "SAPISIDHASH ${currentTime}_${sapisidHash}")
                }
            }
        }
        userAgent(client.userAgent)
        parameter("prettyPrint", false)
    }

    /**
     * Simple retry wrapper for transient IO errors (socket aborts, timeouts).
     * Retries the given block up to [maxAttempts] times with exponential backoff.
     * Cancellation is respected since [delay] will throw if the coroutine is cancelled.
     */
    private suspend fun <T> withRetry(
        maxAttempts: Int = 3,
        initialDelay: Long = 300L,
        factor: Double = 2.0,
        block: suspend () -> T,
    ): T {
        var currentDelay = initialDelay
        var attempt = 0
        while (true) {
            try {
                return block()
            } catch (e: IOException) {
                attempt++
                if (attempt >= maxAttempts) throw e
                val jitter = (Math.random() * 200).toLong()
                delay(currentDelay + jitter)
                currentDelay = (currentDelay * factor).toLong()
            }
        }
    }

    internal suspend fun musicSearch(client: YouTubeClient, query: String, params: String) =
        withRetry(maxAttempts = 2) {
            awaitSearchSlot()
            onTransport(player = false) { searchRequest(it, client, query, params, null) }
        }

    suspend fun search(
        client: YouTubeClient,
        query: String? = null,
        params: String? = null,
        continuation: String? = null,
    ) = withRetry {
        try {
            searchRequest(httpClient, client, query, params, continuation)
        } catch (failure: IOException) {
            // Retire stale idle sockets after a transport failure, never on a server refusal.
            // Active streams, credentials, proxy and rate limits stay intact.
            if (failure !is java.net.UnknownHostException && failure !is javax.net.ssl.SSLException)
                connections.evictAll()
            throw failure
        }
    }

    private suspend fun searchRequest(transport: HttpClient, client: YouTubeClient, query: String?, params: String?, continuation: String?) =
        transport.post("search") {
            ytClient(client, setLogin = useLoginForBrowse)
            setBody(
                SearchBody(
                    context = client.toContext(
                        locale,
                        visitorData,
                        if (useLoginForBrowse) dataSyncId else null
                    ),
                    query = query,
                    params = params
                )
            )
            parameter("continuation", continuation)
            parameter("ctoken", continuation)
        }

    suspend fun player(
        client: YouTubeClient,
        videoId: String,
        playlistId: String?,
        signatureTimestamp: Int?,
        poToken: String? = null,
    ) = withRetry {
        onTransport(player = true) { transport ->
            transport.post("player") {
                ytClient(client, setLogin = true)
                setBody(
                    PlayerBody(
                        context = client.toContext(locale, visitorData, dataSyncId).let {
                            if (client.isEmbedded) {
                                it.copy(
                                    thirdParty = Context.ThirdParty(
                                        embedUrl = "https://www.youtube.com/watch?v=${videoId}"
                                    )
                                )
                            } else it
                        },
                        videoId = videoId,
                        playlistId = playlistId,
                        playbackContext = if (client.useSignatureTimestamp && signatureTimestamp != null) {
                            PlayerBody.PlaybackContext(
                                PlayerBody.PlaybackContext.ContentPlaybackContext(
                                    signatureTimestamp
                                )
                            )
                        } else null,
                        serviceIntegrityDimensions = if (client.useWebPoTokens && poToken != null) {
                            PlayerBody.ServiceIntegrityDimensions(poToken)
                        } else null,
                    )
                )
            }
        }
    }

    suspend fun getSwJsData() = withRetry { httpClient.get("https://music.youtube.com/sw.js_data") }

    
    private suspend fun returnYouTubeDislike(videoId: String) = withRetry {
        httpClient.get("https://returnyoutubedislikeapi.com/Votes?videoId=$videoId") {
            contentType(ContentType.Application.Json)
        }
    }


}
