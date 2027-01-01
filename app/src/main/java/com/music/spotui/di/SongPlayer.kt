package com.music.spotui.di

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.os.PowerManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import com.metrolist.innertube.YouTube
import com.metrolist.innertube.models.SongItem
import com.metrolist.innertube.utils.YouTubeUrlParser
import com.music.spotui.sync.SharedSongLinks
import com.music.spotui.sync.SongLinkEdit
import com.music.spotui.sync.SongLinkTrack
import com.metrolist.music.constants.AudioQuality
import com.metrolist.music.utils.YTPlayerUtils
import com.music.spotui.data.api.LyricsApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.Normalizer
import kotlin.math.abs
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sin

/**
 * Plays audio resolved from YouTube. The `song` argument is a "title artist"
 * search query (set by the Spotify-backed data layer): it's matched to a
 * YouTube video, whose stream URL is resolved via the ported [YTPlayerUtils]
 * flow (cipher / PoToken / sabr) and handed to ExoPlayer.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@kotlin.OptIn(androidx.media3.common.util.UnstableApi::class)
object SongPlayer {
    private const val TAG = "SongPlayer"
    private const val VERBOSE_MATCH_DIAGNOSTICS = false
    private const val SPOTIFY_TRACK_PREFIX = "spotify:track:"
    private var player: ExoPlayer? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())

    // Both players overlap during crossfade but must share one AudioFocusRequest.
    // ExoPlayer's per-instance focus manager must NOT toggle focus on release/swap.
    private var focusOwner: PlaybackAudioFocus? = null
    private var pausedForTransientFocusLoss = false
    internal fun isWaitingForTransientAudioFocus(): Boolean = pausedForTransientFocusLoss && playWhenResolved
    private var focusDucked = false

    private fun ensurePlaybackFocus(context: Context): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        val owner = focusOwner ?: PlaybackAudioFocus(context.applicationContext, ::onAudioFocusChanged)
            .also { focusOwner = it }
        return owner.acquire().also { granted ->
            if (granted) pausedForTransientFocusLoss = false
        }
    }

    private fun onAudioFocusChanged(change: Int) {
        // Android dispatches this callback on the main looper (see PlaybackAudioFocus).
        Log.i("SpotidroidTransition", "session audio focus change=$change crossfade=$isCrossfading")
        appCtx?.let {
            com.music.spotui.ui.notification.PlaybackLifecycleDiagnostics.record(it,
                "audio_focus change=$change playing=${player?.isPlaying} " +
                "playWhenReady=${player?.playWhenReady} resolving=$playbackResolving")
        }
        when (change) {
            android.media.AudioManager.AUDIOFOCUS_GAIN -> {
                focusDucked = false
                // Crossfade is canceled on a focus loss; resume only if the user
                // had not explicitly paused playback in the meantime.
                if (pausedForTransientFocusLoss && playWhenResolved) {
                    pausedForTransientFocusLoss = false
                    player?.playWhenReady = true
                }
                // During the tail the envelope restores both levels on its next frame.
                if (fadingOut == null) player?.volume = 1f
            }
            android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                if (focusDucked) return
                focusDucked = true
                fadingOut?.let { it.volume *= 0.2f }
                player?.let { it.volume *= 0.2f }
                secondaryPlayer?.volume = secondaryPlayer?.volume?.times(0.2f) ?: 0f
            }
            android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                if (playWhenResolved) pausedForTransientFocusLoss = true
                cancelCrossfade()
                player?.playWhenReady = false
                publishPlaybackIntent()
            }
            android.media.AudioManager.AUDIOFOCUS_LOSS -> {
                focusOwner?.markLost()
                pausedForTransientFocusLoss = false
                // A permanent interruption is not a user-initiated pause. Do not
                // automatically restart when focus changes again.
                pause()
            }
        }
    }

    private fun releasePlaybackFocus() {
        pausedForTransientFocusLoss = false
        focusDucked = false
        focusOwner?.release()
    }

    /** Every ExoPlayer is constructed on the main looper. Never call it from IO threads. */
    private inline fun onPlayerThread(crossinline action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action()
        else mainHandler.post { action() }
    }

    /** Reject late stream-resolution results from previous play/next/previous commands. */
    private val playbackGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var playbackResolving = false
    @Volatile var onPlaybackIntentChanged: (() -> Unit)? = null

    private fun publishPlaybackIntent() {
        onPlayerThread { onPlaybackIntentChanged?.invoke();com.music.spotui.sync.GoogleDeviceSync.onPlaybackActivityChanged();com.music.spotui.sync.CloudPlayback.playbackChanged() }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private val activeWakeLockTags = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** The MainActivity/Android Auto MediaController binds PlaybackService.
     * Media3, not a bare startForegroundService(), owns FGS promotion.
     */
    @Deprecated("Use a MediaController to connect to PlaybackService")
    fun ensureServiceStarted(context: Context) {
        // Intentionally not calling startForegroundService here: URL resolution may
        // take longer than Android's 5-second foreground-notification deadline.
        Log.d(TAG, "PlaybackService is bound through MediaController: ${context.packageName}")
    }

    @Synchronized
    fun acquireWakeLock(context: Context, tag: String = "spotui:playback", timeoutMs: Long = 60_000L) {
        runCatching {
            val appContext = context.applicationContext
            appCtx = appContext

            // ExoPlayer manages continuous playback wakelocks via WAKE_MODE_LOCAL.
            // This extra lock only protects bounded stream-resolution/transition work.
            val boundedTimeout = timeoutMs.coerceIn(1_000L, 90_000L)
            val expiry = SystemClock.elapsedRealtime() + boundedTimeout
            activeWakeLockTags[tag] = expiry

            if (wakeLock == null) {
                val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Spotidroid:AudioWakeLock")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld != true) {
                wakeLock?.acquire(boundedTimeout)
            }

            // Avoid a permanent HIGH_PERF Wi-Fi lock: it drains battery and does not
            // stop OEMs from killing the process. Media3 owns playback power management.
        }.onFailure { Log.w(TAG, "Failed to acquire wake/wifi lock for $tag", it) }
    }

    @Synchronized
    fun releaseWakeLock(tag: String? = null) {
        runCatching {
            if (tag != null) {
                activeWakeLockTags.remove(tag)
            } else {
                activeWakeLockTags.clear()
            }

            val now = SystemClock.elapsedRealtime()
            activeWakeLockTags.entries.removeIf { it.value <= now }

            if (activeWakeLockTags.isEmpty()) {
                activeWakeLockTags.clear()
                if (wakeLock?.isHeld == true) {
                    runCatching { wakeLock?.release() }
                }
            }
        }.onFailure { Log.w(TAG, "Failed to release wake/wifi lock for $tag", it) }
    }

    // Cache of resolved stream URLs keyed by the "title artist" query, so replays
    // and prefetched neighbours start instantly instead of re-hitting the network.
    private val streamCache = java.util.concurrent.ConcurrentHashMap<String, String>()
    // Which engine each cached stream came from ("YouTube", "Lossless • …") so a
    // cache hit can restore the correct source badge.
    private val sourceCache = java.util.concurrent.ConcurrentHashMap<String, String>()
    // Cache of resolved YouTube video candidates keyed by the play query
    private val videoCandidatesCache = java.util.concurrent.ConcurrentHashMap<String, List<String>>()
    // When a cached stream URL was last confirmed valid. Fresh URLs skip the network re-validation.
    private val streamValidatedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    // Signed CDN URLs must never outlive their actual expiry. The disk cache is
    // independently time-bounded by StreamCachePref; this protects session memory.
    private val streamExpiresAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    @Volatile private var spotifyWebPlaybackSelected = false
    // A seek while a network URL is being resolved is an intent, not a no-op.
    @Volatile private var pendingSeekQuery: String? = null
    @Volatile private var pendingSeekMs: Long = 0L
    private const val STREAM_REVALIDATE_MS = 5 * 60_000L
    // Cache of track integrated loudness (in dB relative to -14 LUFS) for volume normalization
    private val loudnessCache = java.util.concurrent.ConcurrentHashMap<String, Double>()
    private val youtubeGainCache = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Double>>()

    private fun rememberYouTubeGain(context: Context, query: String, sourceUrl: String, relative: Double?, perceptual: Double?) {
        val gain = com.music.spotui.audio.YouTubeVolume.correctionDb(relative, perceptual)
        if (gain != null) youtubeGainCache[query] = sourceUrl to gain else youtubeGainCache.remove(query)
        com.music.spotui.data.preferences.AudioLoudnessPref.put(context, query, sourceUrl, gain)
    }

    private fun prepareNormalization(normalizer: com.music.spotui.audio.VolumeNormalizationAudioProcessor?, query: String, sourceUrl: String) {
        val ctx = appCtx ?: com.music.spotui.MyApplication.instance
        val gain = youtubeGainCache[query]?.takeIf { it.first == sourceUrl }?.second
            ?: com.music.spotui.data.preferences.AudioLoudnessPref.get(ctx, query, sourceUrl)
        normalizer?.apply {
            setTrackLoudness(loudnessCache[query])
            setYouTubeGainDb(gain)
            beginTrack()
        }
    }

    private val resolutionCacheLock = Any()
    private var resolutionCacheGeneration = 0L

    @kotlin.OptIn(androidx.media3.common.util.UnstableApi::class)
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun clearCaches(context: Context) {
        val appContext = context.applicationContext
        com.music.spotui.data.api.ResolvedSongArtwork.invalidateAll(appContext)
        val activeQuery = loadedQuery ?: currentRequest
        val activeStream = streamCache[activeQuery]
        val activeCacheKey = activeStream?.let { url ->
            com.music.spotui.audio.LosslessCacheKeyFactory.buildCacheKey(trackIdRegistry[activeQuery], url)
        }
        synchronized(resolutionCacheLock) {
            resolutionCacheGeneration++
            podcastPlayback.clear()
            streamCache.clear()
            preparedPlayback.clear()
            queuedAudio.clear()
            queueSearchRounds.clear()
            sourceCache.clear()
            qualityCache.clear()
            qualityTierCache.clear()
            videoCandidatesCache.clear()
            streamValidatedAt.clear()
            streamExpiresAt.clear()
            loudnessCache.clear()
            youtubeGainCache.clear()
            searchBroker.clear()
            // Preserve song -> manual stream key mapping for the current queue.
            // It is user data, NOT an ephemeral network resolution cache.
            providerBlocklist.clear()
            durationVerified.clear()
            // Let an active lookup finish with the session it started with.
            if (!playbackResolving) com.metrolist.music.utils.YTPlayerUtils.resetSession(appContext)
            com.music.spotui.data.preferences.clearAllCachedStreams(appContext)
            // User-selected alternative streams are preferences, not disposable caches.
            // Clearing transient bytes must never erase manual stream overrides.
            com.music.spotui.data.preferences.clearAllResolvedVideos(appContext)
        }
        runCatching {
            mediaCache?.keys?.forEach { key ->
                if (key != activeCacheKey) runCatching { mediaCache?.removeResource(key) }
            }
        }

        // No stop/clearMediaItems/playSong here: clearing cache leaves playback intact.
    }

    @Volatile private var clearingPlaybackCache = false
    @Volatile private var resumeAfterCacheClear = true
    private val cacheCleanupMutex = kotlinx.coroutines.sync.Mutex()

    /** Complete user-requested cleanup. Manual overrides and downloaded files are separate stores. */
    suspend fun clearPlaybackCache(context: Context) = cacheCleanupMutex.withLock {
        withContext(NonCancellable) {
            val app = context.applicationContext
            data class Resume(val query: String, val position: Long, val playing: Boolean, val generation: Long, val remote: Boolean)
            clearingPlaybackCache = true
            val resume = withContext(Dispatchers.Main) {
                val remote = webPlaybackActive()
                val query = currentRequest.ifBlank { loadedQuery.orEmpty() }
                val position = if (loadedQuery == query) player?.currentPosition?.coerceAtLeast(0L) ?: 0L else 0L
                val playing = playWhenResolved && (playbackResolving || player?.playWhenReady == true)
                if (!remote) {
                    stop()
                    player?.clearMediaItems()
                    boundState?.setPlaying(false)
                }
                resumeAfterCacheClear = true
                Resume(query, position, playing, playbackGeneration.get(), remote)
            }
            try {
                withContext(Dispatchers.IO) {
                    val preloads = prefetchJobs.values.toList()
                    preloads.forEach { it.cancel() }
                    queueWriters.forEach { it() }
                    preloads.joinAll()
                    currentFill?.cancelAndJoin()
                    streamResolutions.cancelAllAndJoin()
                    podcastPlayback.cancelAllAndJoin()
                    // Downloads may share a raw search: their old results cannot refill the new cache generation.
                    clearCaches(app)
                    YTPlayerUtils.clearExtractionCache()
                    // Open an existing disk cache even when no player was initialized this session.
                    val cache = mediaCache(app)
                    cache.keys.toList().forEach { cache.removeResource(it) }
                    check(cache.cacheSpace == 0L) { "Temporary audio could not be fully cleared" }
                }
            } finally {
                withContext(NonCancellable + Dispatchers.Main) {
                    clearingPlaybackCache = false
                    // A later play/skip/pause command wins over this maintenance operation.
                    if (!resume.remote && playbackGeneration.get() == resume.generation && resume.query.isNotBlank()) {
                        if (resume.playing && resumeAfterCacheClear) {
                            playSong(resume.query, app, isRecovery = true)
                            seekTo(resume.position)
                        } else {
                            setRestorePoint(resume.query, resume.position)
                        }
                    }
                }
            }
        }
    }

    fun onQualitySettingChanged(context: Context) {
        val appContext = context.applicationContext
        // Quality changes intentionally replace an old-quality pending resolution.
        streamResolutions.cancelAll()
        podcastPlayback.cancelAll()
        clearCaches(appContext)
        val currentSong = loadedQuery ?: currentRequest
        if (currentSong.isNotBlank()) {
            scope.launch {
                val p = player ?: return@launch
                val positionMs = withContext(Dispatchers.Main) { runCatching { p.currentPosition }.getOrDefault(0L) }
                val wasPlaying = withContext(Dispatchers.Main) { runCatching { p.isPlaying || p.playWhenReady }.getOrDefault(false) }
                val newStreamUrl = resolveStreamUrl(currentSong, appContext, forPlayback = true) ?: return@launch
                if (loadedQuery == currentSong || currentRequest == currentSong) {
                    withContext(Dispatchers.Main) {
                        val activePlayer = player ?: return@withContext
                        prepareNormalization(currentPlayerNormalizer, currentSong, newStreamUrl)
                        activePlayer.setMediaItem(
                            buildMediaItem(newStreamUrl, streamMimeType(newStreamUrl)),
                            positionMs,
                        )
                        activePlayer.prepare()
                        activePlayer.playWhenReady = wasPlaying
                    }
                }
            }
        }
    }

    @Volatile var losslessStreaming = false
    @Volatile var losslessHiRes = true

    val resolutionLogs = java.util.concurrent.ConcurrentLinkedQueue<String>()

    private val resolutionLogClock = ThreadLocal.withInitial {
        java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
    }
    fun logResolution(msg: String) {
        val time = resolutionLogClock.get()!!.format(java.util.Date())
        resolutionLogs.add("[$time] $msg")
        while (resolutionLogs.size > 50) resolutionLogs.poll()
    }

    private val trackPrefixRegex = Regex("^(spotify:track:[a-zA-Z0-9]+|yt:[a-zA-Z0-9_-]+)")
    private val youtubeIdRegex = Regex("""[A-Za-z0-9_-]{11}""")
    private val artistSplitRegex = Regex("""[,&]|\band\b""", RegexOption.IGNORE_CASE)
    private val remixSuffixRegex = Regex("(remix|rmx)$", RegexOption.IGNORE_CASE)
    // Colas inocuas que pueden seguir al título sin cambiar la grabación ("... Official Audio", "... HD").
    private val neutralTitleTailRegex = Regex(
        "^(official|audio|video|lyrics?|visualizer|music|hd|hq|4k|remaster(ed)?|version|album|original|explicit|clean|\\d{4})+$"
    )
    private val radioEditRegex = Regex("\\b(radio (version|edit|mix)|single (version|edit))\\b", RegexOption.IGNORE_CASE)
    private val lyricsUploadRegex = Regex("\\b(lyrics?|lyric video|with lyrics)\\b", RegexOption.IGNORE_CASE)
    private val lyricsTitleDecorationRegex = Regex(
        "\\s*[\\(\\[][^\\)\\]]*\\b(?:official\\s+)?(?:lyric(?:s)?(?:\\s+video)?|with\\s+lyrics)\\b[^\\)\\]]*[\\)\\]]",
        RegexOption.IGNORE_CASE,
    )
    private val lyricsTitleSuffixRegex = Regex(
        "\\s*[-–—|]\\s*(?:official\\s+)?(?:lyric(?:s)?(?:\\s+video)?|with\\s+lyrics)\\s*$",
        RegexOption.IGNORE_CASE,
    )

    // Lyrics labels are presentation/upload decorations, not recording identity.
    // Remove them before title/flag comparison so e.g.
    // "Full of Life", "Full of Life (Lyric Video)" and
    // "Full of Life (With Lyrics)" compare as the same title.
    private val lyricsMatchTextCache = com.music.spotui.util.BoundedMemoizer<String, String>(512)
    private fun cleanLyricsTitleForMatch(title: String): String =
        lyricsMatchTextCache.getOrCompute(title) { cleanLyricsTitleForMatchUncached(title) }

    private fun cleanLyricsTitleForMatchUncached(title: String): String {
        var cleaned = title
        repeat(3) {
            cleaned = cleaned.replace(lyricsTitleDecorationRegex, "")
            cleaned = cleaned.replace(lyricsTitleSuffixRegex, "")
            cleaned = cleaned.trim().trim('-', '–', '—', '|').trim()
        }
        return cleaned
    }

    private val trackTitleCache = com.music.spotui.util.BoundedMemoizer<Pair<String, String>, String>(512)
    private fun cleanTrackTitle(raw: String, artist: String): String =
        trackTitleCache.getOrCompute(raw to artist) { cleanTrackTitleUncached(raw, artist) }

    private fun cleanTrackTitleUncached(raw: String, artist: String): String {
        var title = raw
        if (title.contains("|")) {
            title = title.substringAfter("|")
        }
        title = title.replace(trackPrefixRegex, "").trim()
        if (artist.isNotBlank()) {
            val artistPattern = Regex("""\s*[-–—]?\s*${Regex.escape(artist)}\s*$""", RegexOption.IGNORE_CASE)
            title = title.replace(artistPattern, "").trim()
            artist.split(',', '&', '/', ';').map { it.trim() }.filter { it.isNotBlank() }.forEach { a ->
                val individualPattern = Regex("""\s*[-–—]?\s*${Regex.escape(a)}\s*$""", RegexOption.IGNORE_CASE)
                title = title.replace(individualPattern, "").trim()
            }
        }
        return title.ifBlank { raw }
    }

    @Volatile var webPlayerEnabled = false
    @Volatile var youtubeEnabled = true
    @Volatile var deezerEnabled = true

    @Volatile var currentSource: String = "YouTube"
        private set
    @Volatile var currentQuality: String = ""
        private set

    @Volatile private var lastYtFailureReason: String? = null

    private fun updateResolveStatus(isResolving: Boolean, status: String = "") {
        boundState?.updateResolveState(isResolving, status)
    }
    private val qualityCache = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val qualityTierCache = java.util.concurrent.ConcurrentHashMap<String, String>()
    private data class PreparedMatchInput(val spotifyId: String?, val metadata: TrackMatchMetadata?,
        val duration: Int?, val tier: String)
    // Keep the result of the queue's own selection even after the visible queue
    // window advances. The cache span, identity and current overrides are rechecked.
    private val queuedAudio = com.music.spotui.util.ExpiringLruCache<String, QueueAudio<PreparedMatchInput>>(12, 12 * 60 * 60_000L)

    private fun queueInput(song: String, context: Context): PreparedMatchInput {
        val alt = alternativeStreamForPlayback(song, context)
        val tier = com.music.spotui.data.preferences.currentStreamingQuality(context).name +
            "|" + explicitRegistry[song] + "|" + matchCacheVersion(song) + "|" + alt?.type + "|" + alt?.value +
            "|" + com.music.spotui.data.preferences.useSongLinks(context)
        return preparedMatchInput(song, tier)
    }

    private fun cachedQueueAudio(song: String, context: Context): QueueAudio<PreparedMatchInput>? {
        val entry = queuedAudio.get(song) ?: return null
        val linkedVideo = if (com.music.spotui.data.preferences.useSongLinks(context))
            driveLink(song)?.videoId else null
        return entry.takeIf {
            it.reusable(queueInput(song, context), linkedVideo) { key, bytes ->
                runCatching { mediaCache(context).isCached(key, 0, bytes) }.getOrDefault(false)
            }
        }
    }

    private val preparedPlayback = PreparedPlaybackCache<String, PreparedMatchInput, String>()
    private fun preparedMatchInput(query: String, tier: String) = PreparedMatchInput(
        trackIdRegistry[query] ?: spotifyTrackIdForPlayback(query),
        registeredMetadataInputs[query]?.second ?: metadataRegistry[query], durationRegistry[query], tier)
    private val trackIdRegistry = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val isrcRegistry = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val alternativeKeyRegistry = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun registerLossless(pairs: List<Pair<String, String>>) {
        pairs.forEach { (query, spotifyId) -> registerLossless(query, spotifyId) }
    }

    private fun registerLossless(query: String, spotifyId: String) {
        if (query.isNotBlank() && spotifyId.isNotBlank()) trackIdRegistry[query] = spotifyId
    }

    fun registerIsrc(spotifyTrackId: String, isrc: String) {
        if (spotifyTrackId.isNotBlank() && isrc.isNotBlank()) {
            isrcRegistry[spotifyTrackId] = isrc
        }
    }

    fun registerAlternativeKeys(pairs: List<Pair<String, String>>) {
        pairs.forEach { (query, key) -> registerAlternativeKeys(query, key) }
    }

    private fun registerAlternativeKeys(query: String, key: String) {
        if (query.isNotBlank() && key.isNotBlank()) alternativeKeyRegistry[query] = key
    }

    private val explicitRegistry = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    fun registerExplicit(pairs: List<Pair<String, Boolean>>) {
        pairs.forEach { (query, explicit) -> registerExplicit(query, explicit) }
    }

    private fun registerExplicit(query: String, explicit: Boolean) {
        // Persisted queues from older builds lost contentRating. They must not
        // overwrite an edition that was just verified against Spotify.
        if (query.isNotBlank() && !hasRecentVerifiedMetadata(query)) explicitRegistry[query] = explicit
    }

    private val durationRegistry = java.util.concurrent.ConcurrentHashMap<String, Int>()

    fun registerDuration(pairs: List<Pair<String, Int>>) {
        pairs.forEach { (query, ms) -> registerDuration(query, ms) }
    }

    private fun registerDuration(query: String, ms: Int) {
        if (query.isNotBlank() && ms > 0) {
            durationRegistry[query] = ms
            approxDurationQueries.remove(query)
        }
    }

    data class TrackMatchMetadata(
        val title: String,
        val artist: String,
        val album: String,
    )

    private val metadataRegistry =
        java.util.concurrent.ConcurrentHashMap<String, TrackMatchMetadata>()
    private val registeredMetadataInputs =
        java.util.concurrent.ConcurrentHashMap<String, Pair<String?, TrackMatchMetadata>>()
    private val editedMatchQueries = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun matchCacheVersion(query: String): String = if (query in editedMatchQueries) "edited-v1" else ""

    fun registerMetadata(pairs: List<Pair<String, TrackMatchMetadata>>) {
        pairs.forEach { (query, meta) -> registerMetadata(query, meta) }
    }

    private fun registerMetadata(query: String, meta: TrackMatchMetadata) {
        if (query.isNotBlank() && meta.title.isNotBlank()) {
            val input = trackIdRegistry[query] to meta
            val previous = registeredMetadataInputs.put(query, input)
            // Registering unchanged local rows must not undo an exact-ID
            // repair and trigger another network lookup on every skip.
            if (previous != input || !hasRecentVerifiedMetadata(query)) metadataRegistry[query] = meta
        }
    }

    @Volatile private var currentRequest: String = ""
    @Volatile private var loadedQuery: String? = null
    private var foregroundPlaybackJob: Job? = null
    @Volatile private var playWhenResolved = true

    @Volatile private var metaTitle: String = ""
    @Volatile private var metaArtist: String = ""
    @Volatile private var metaCover: String = ""

    private val metadataGeneration = java.util.concurrent.atomic.AtomicLong(0L)

    fun setNowPlayingMeta(title: String, artist: String, coverUri: String) {
        val generation = metadataGeneration.incrementAndGet()
        metaTitle = title
        metaArtist = artist
        metaCover = coverUri
        if (currentMediaId == null && boundState != null) {
            val id = boundState?.songId?.value ?: 0
            if (id != 0) currentMediaId = "song/$id"
        }
        val targetMediaId = boundState?.songId?.value?.takeIf { it != 0 }?.let { "song/$it" }
            ?: currentMediaId
        refreshArtworkInBackground(targetMediaId, coverUri)
        if (player != null && (title.isNotBlank() || artist.isNotBlank())) {
            scope.launch(Dispatchers.Main) {
                if (metadataGeneration.get() != generation) return@launch
                val p = player ?: return@launch
                val item = p.currentMediaItem ?: return@launch
                val expectedId = boundState?.songId?.value?.let { "song/$it" }
                if (expectedId != null && item.mediaId != expectedId) return@launch
                if (item.mediaMetadata.title != title || item.mediaMetadata.artist != artist) {
                    val updatedMeta = item.mediaMetadata.buildUpon()
                        .setTitle(title)
                        .setArtist(artist)
                        .build()
                    val updatedItem = item.buildUpon().setMediaMetadata(updatedMeta).build()
                    p.replaceMediaItem(p.currentMediaItemIndex.coerceAtLeast(0), updatedItem)
                }
            }
        }
    }

    private fun refreshArtworkInBackground(songIdStr: String?, coverUrl: String) {
        if (coverUrl.isBlank() || coverUrl.startsWith("file:") || coverUrl.startsWith("content:")) return
        val generation = metadataGeneration.get()
        val ctx = appCtx ?: com.music.spotui.MyApplication.instance
        val cleanId = songIdStr?.removePrefix("song/")?.removePrefix("playlist/")?.removePrefix("album/")?.trim()
        scope.launch(Dispatchers.IO) {
            awaitAudioStartup()
            if (metadataGeneration.get() != generation) return@launch
            val file = runCatching {
                com.bumptech.glide.Glide.with(ctx)
                    .downloadOnly()
                    .load(coverUrl)
                    .submit()
                    .get()
            }.getOrNull()
            if (file != null && file.exists()) {
                val dir = java.io.File(ctx.filesDir, "downloads")
                if (!cleanId.isNullOrBlank() && com.music.spotui.data.preferences.isDownloaded(ctx, cleanId)) {
                    val dest = java.io.File(dir, "${cleanId}_cover.jpg")
                    if (!dest.exists()) runCatching { file.copyTo(dest, overwrite = true) }
                }
                withContext(Dispatchers.Main) {
                    if (metadataGeneration.get() != generation || metaCover != coverUrl || currentMediaId != songIdStr) return@withContext
                    val p = player ?: return@withContext
                    val item = p.currentMediaItem ?: return@withContext
                    if (songIdStr != null && item.mediaId != songIdStr) return@withContext
                    val expectedId = boundState?.songId?.value?.let { "song/$it" }
                    if (expectedId != null && item.mediaId != expectedId) return@withContext
                    val contentUri = com.music.spotui.util.ArtworkContentProvider.getContentUri(file)
                    if (item.mediaMetadata.artworkUri == contentUri) return@withContext
                    val metaBuilder = item.mediaMetadata.buildUpon()
                    com.music.spotui.util.ArtworkHelper.attachLocalFileArtwork(metaBuilder, file)
                    val updatedItem = item.buildUpon().setMediaMetadata(metaBuilder.build()).build()
                    p.replaceMediaItem(p.currentMediaItemIndex.coerceAtLeast(0), updatedItem)
                }
            }
        }
    }

    fun buildSpotifyPlayQuery(spotifyTrackId: String, title: String, artist: String): String {
        val cleanArtist = artist.replace(",", " ").replace("  ", " ").trim()
        val searchText = listOf(cleanSpotifySearchTitle(title), cleanArtist)
            .filter { it.isNotBlank() }
            .joinToString(" ")
        return if (spotifyTrackId.isBlank()) searchText else "$SPOTIFY_TRACK_PREFIX$spotifyTrackId|$searchText"
    }

    private val featSearchPattern = Regex("""\s*[\(\[]\s*(feat|ft)\..*?[\)\]]""", RegexOption.IGNORE_CASE)
    private val remasterTitlePatterns = listOf(
        Regex("""\s*[-–—]\s*(\d{4}\s*)?remaster(ed)?.*$""", RegexOption.IGNORE_CASE),
        Regex("""\s*[\(\[]\s*(\d{4}\s*)?remaster(ed)?.*?[\)\]]""", RegexOption.IGNORE_CASE),
        Regex("""\s*[\(\[]\s*(deluxe|anniversary|special|expanded)\s*(edition|version)?.*?[\)\]]""", RegexOption.IGNORE_CASE),
    )

    private fun cleanSpotifySearchTitle(title: String): String {
        var cleaned = title.replace(featSearchPattern, "")
        for (pattern in remasterTitlePatterns) {
            cleaned = cleaned.replace(pattern, "")
        }
        return cleaned.trim()
    }

    private fun searchTextForPlayback(song: String): String {
        val meta = metadataRegistry[song]
        if (meta != null && meta.artist.isNotBlank() && meta.title.isNotBlank()) {
            val cleanArtist = meta.artist.replace(",", " ").replace("  ", " ").trim()
            return "$cleanArtist ${cleanSpotifySearchTitle(meta.title)}"
        }
        val matchSong = boundState?.queue?.value?.firstOrNull { it.url == song }
        if (matchSong != null && matchSong.singer.isNotBlank() && matchSong.title.isNotBlank()) {
            val cleanArtist = matchSong.singer.replace(",", " ").replace("  ", " ").trim()
            return "$cleanArtist ${cleanSpotifySearchTitle(matchSong.title)}"
        }
        return when {
            song.startsWith(SPOTIFY_TRACK_PREFIX) && song.contains('|') ->
                song.substringAfter('|').ifBlank { song }
            song.startsWith("yt_ep:") && song.contains('|') ->
                song.substringAfter('|').ifBlank { song }
            else -> song
        }
    }

    private fun spotifyTrackIdForPlayback(song: String): String? =
        if (song.startsWith(SPOTIFY_TRACK_PREFIX)) {
            song.removePrefix(SPOTIFY_TRACK_PREFIX).substringBefore('|').takeIf { it.isNotBlank() }
        } else {
            null
        }

    fun videoIdFromYouTubeLink(text: String): String? =
        YouTubeUrlParser.extractVideoId(text)
            ?: text.trim().takeIf { it.matches(youtubeIdRegex) }

    fun clearMediaCacheForTrack(context: Context, song: String) {
        runCatching {
            val cache = mediaCache(context)
            val spotifyId = trackIdRegistry[song] ?: spotifyTrackIdForPlayback(song)
            val key = com.music.spotui.audio.LosslessCacheKeyFactory.buildCacheKey(spotifyId, song)
            cache.removeResource(key)
        }
    }

    fun invalidateResolvedStream(song: String, preserveMedia:Boolean=false) {
        podcastPlayback.invalidate(song)
        // A track edit must not cancel unrelated queue or story work.
        val video = PodcastPlayback.videoId(song) ?: appCtx?.let { StreamSelections.get(it, song)?.videoId }
            ?: videoIdFromYouTubeLink(song) ?: song.removePrefix("yt_local:").takeIf { song.startsWith("yt_local:") }
        if (!video.isNullOrBlank()) YTPlayerUtils.invalidateRecording(video)
        resolvedLengths.remove(song)
        streamCache.remove(song)
        renewing.remove(song)
        preloadStates.update { it - song }
        preparedPlayback.remove(song)
        queuedAudio.remove(song)
        queueSearchRounds.remove(song)
        sourceCache.remove(song)
        qualityCache.remove(song)
        qualityTierCache.remove(song)
        streamValidatedAt.remove(song)
        streamExpiresAt.remove(song)
        videoCandidatesCache.keys.removeAll { it.startsWith("$song|") }
        appCtx?.let { ctx ->
            com.music.spotui.data.preferences.clearCachedVideoId(ctx, song)
            com.music.spotui.data.preferences.clearCachedStream(ctx, song)
            if(!preserveMedia)clearMediaCacheForTrack(ctx, song)
        }
    }

    private val ignoredDriveLinks = java.util.concurrent.ConcurrentHashMap<String, SongLinkEdit>()
    private val failedDriveOverrides = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun driveLinkKey(query: String, spotifyId: String? = trackIdRegistry[query] ?: spotifyTrackIdForPlayback(query)): String? =
        SharedSongLinks.key(if (query in editedMatchQueries) "edited:$query" else query,
            spotifyId.takeUnless { query in editedMatchQueries })

    private fun driveLink(query: String): SongLinkEdit? {
        val link = SharedSongLinks.get(driveLinkKey(query))
        val ignored = ignoredDriveLinks[query] ?: return link
        if (ignored == link) return null
        ignoredDriveLinks.remove(query, ignored)
        return link
    }

    private fun forgetDriveLink(query: String, key: String?, link: SongLinkEdit? = SharedSongLinks.get(key)) {
        if (link != null) ignoredDriveLinks[query] = link
        SharedSongLinks.invalidate(key, link)
    }

    internal fun onPlaybackLinkFailed(query: String, context: Context) {
        if (!com.music.spotui.data.preferences.useSongLinks(context)) return
        val key = driveLinkKey(query)
        val saved = SharedSongLinks.get(key) ?: return
        if (StreamSelections.get(context, query)?.videoId == saved.videoId) {
            saved.videoId?.takeIf { saved.manual }?.let { failedDriveOverrides[query] = it }
            forgetDriveLink(query, key, saved)
        }
    }

    fun invalidateSongCache(
        song: com.music.spotui.data.entity.SongsModel,
        context: Context,
        reloadIfPlaying: Boolean = true,
        clearAltStream: Boolean = true,
        refreshLink: Boolean = false,
    ) {
        com.music.spotui.data.api.ResolvedSongArtwork.invalidate(context,song)
        StreamSelections.get(context, song.url)?.videoId?.let(YTPlayerUtils::invalidateRecording)
        StreamSelections.clear(context,song.url)
        failedDriveOverrides.remove(song.url)
        val key = driveLinkKey(song.url, song.spotifyTrackId.ifBlank {
            trackIdRegistry[song.url] ?: spotifyTrackIdForPlayback(song.url).orEmpty()
        })
        val alternative = com.music.spotui.data.preferences.getAlternativeStream(
            context, com.music.spotui.data.preferences.alternativeStreamKey(song),
        )
        if (key != null && !refreshLink && !clearAltStream && alternative?.isYouTube == true) {
            SharedSongLinks.get(key)?.let { ignoredDriveLinks[song.url] = it }
            SharedSongLinks.record(SongLinkTrack(key, song.title, song.singer, song.durationMs.toLong()), alternative.value, manual = true)
        } else {
            forgetDriveLink(song.url, key)
        }
        invalidateSongCacheByUrl(
            songUrl = song.url,
            context = context,
            reloadIfPlaying = reloadIfPlaying,
            clearAltStream = clearAltStream,
            songTitle = song.title,
            songId = song.id
        )
    }

    fun invalidateSongCacheByUrl(
        songUrl: String,
        context: Context,
        reloadIfPlaying: Boolean = true,
        clearAltStream: Boolean = true,
        songTitle: String? = null,
        songId: Int? = null,
    ) {
        if (songUrl.isBlank()) return
        val appContext = context.applicationContext
        com.music.spotui.data.api.ResolvedSongArtwork.invalidateQuery(appContext,songUrl)

        val activeEdit=!reloadIfPlaying && ((songId!=null && songId!=0 && songId!=-1 && songId==boundState?.songId?.value) || boundState?.songUrl?.value==songUrl)
        invalidateResolvedStream(songUrl,preserveMedia=activeEdit)
        streamResolutions.cancel(songUrl)
        streamResolutions.cancel("fresh:$songUrl")
        streamResolutions.cancel(storySelections.workKey(songUrl, fresh = false, preview = true))
        streamResolutions.cancel(storySelections.workKey(songUrl, fresh = true, preview = true))
        // The exact query can be a Spotify synthetic search URI rather than a
        // Spotify ID. Map that URI to the same key the UI used to save the override.
        if (songId != null && songId != 0) {
            val key = if (songId == boundState?.songId?.value) {
                boundState?.queue?.value?.firstOrNull { it.id == songId }?.let {
                    com.music.spotui.data.preferences.alternativeStreamKey(it)
                }
            } else null
            if (!key.isNullOrBlank()) alternativeKeyRegistry[songUrl] = key
        }

        val matchSong = boundState?.queue?.value?.firstOrNull { it.url == songUrl }

        if (clearAltStream) {
            val altKey = alternativeKeyRegistry.remove(songUrl)
            if (altKey != null) {
                com.music.spotui.data.preferences.clearAlternativeStream(appContext, altKey)
            }
            if (matchSong != null) {
                val key = com.music.spotui.data.preferences.alternativeStreamKey(matchSong)
                com.music.spotui.data.preferences.clearAlternativeStream(appContext, key)
            }
            if (songId != null && songId != 0) {
                com.music.spotui.data.preferences.clearAlternativeStream(appContext, "song/$songId")
            }
        }

        refreshEditedPreload(songUrl, appContext)
        val currentPlayingId = boundState?.songId?.value
        val isCurrentlyPlaying = (songId != null && songId != 0 && currentPlayingId == songId) ||
                (boundState?.songUrl?.value == songUrl && songUrl.isNotBlank())

        val title = songTitle ?: matchSong?.title ?: "track"

        if (isCurrentlyPlaying && reloadIfPlaying) {
            // Keep the current seek position across manual stream changes.
            restoreQuery = songUrl
            restorePositionMs = getCurrentPosition().coerceAtLeast(0L)
            cancelCrossfade()
            exoPlayer?.stop()
            exoPlayer?.clearMediaItems()
            android.widget.Toast.makeText(
                appContext,
                "Cache cleared for '$title' — Reloading...",
                android.widget.Toast.LENGTH_SHORT
            ).show()
            playSong(songUrl, appContext, if (songId != null && songId != 0) "song/$songId" else null, isRecovery = true)
        } else {
            android.widget.Toast.makeText(
                appContext,
                "Cache cleared for '$title'",
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun refreshEditedPreload(query: String, context: Context) {
        if (query == currentRequest || query !in prefetchTargets) return
        val old = synchronized(preloadLock) { prefetchJobs[query]?.also { it.cancel() } }
        scope.launch {
            old?.join()
            if (query == currentRequest || query !in prefetchTargets) return@launch
            // A cancelled writer may have published its last partial span in finally.
            preloadStates.update { it - query }
            withContext(Dispatchers.Main) {
                if (query != currentRequest && query in prefetchTargets) refreshQueuePreload(context)
            }
        }
    }

    private fun isNetworkAvailable(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val net = cm?.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    @Volatile private var currentMediaId: String? = null

    private suspend fun streamStillValid(song: String, url: String): Boolean {
        val t = streamValidatedAt[song]
        if (t != null && System.currentTimeMillis() - t < STREAM_REVALIDATE_MS) return true
        val ok = YTPlayerUtils.validateStatus(url)
        if (ok) streamValidatedAt[song] = System.currentTimeMillis()
        return ok
    }

    // ── Recording verification (safety net for every non-YouTube provider) ────
    //
    // Amazon / Qobuz / TIDAL / Deezer / SoundCloud match on their own. When one of them hands
    // back a live/alternate cut, the only reliable tell is its duration. After prepare() we wait
    // for the real duration; if it disagrees with Spotify's, that provider is blocked for the
    // track, its caches are dropped and resolution runs again with the next provider (finally
    // the strict YouTube matcher).

    /** Turn off if a provider reports unreliable durations. */
    @Volatile var durationGuardEnabled = false

    private const val MATCH_PURGE_KEY = "match_v8_purged"
    private val providerBlocklist = java.util.concurrent.ConcurrentHashMap<String, Set<String>>()
    private val durationVerified: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private var durationGuard: androidx.media3.common.Player.Listener? = null
    private var durationGuardPlayer: ExoPlayer? = null

    private fun isProviderSource(source: String): Boolean =
        source.isNotBlank() && source != "YouTube" && source != "Spotify" && source != "Downloaded" &&
                source != "Local file" && !source.startsWith("Alternative")

    /** "Lossless • Qobuz" -> "Qobuz", "SpotiFLAC (Tidal)" -> "SpotiFLAC". */
    private fun providerKeyFromSource(source: String): String? =
        source.substringAfter("• ", source).trim().substringBefore(' ').substringBefore('(').trim()
            .takeIf { it.isNotBlank() }

    private fun expectedDurationMs(song: String): Long? =
        durationRegistry[song]?.toLong()?.takeIf { it > 0 }
            ?: boundState?.queue?.value?.firstOrNull { it.url == song }?.durationMs?.toLong()?.takeIf { it > 0 }

    /**
     * Main thread, right after prepare(). Returns true when the guard has taken over
     * `playWhenReady` (playback starts as soon as the duration is confirmed).
     */
    private fun armDurationGuard(p: ExoPlayer, song: String, ctx: Context): Boolean {
        durationGuard?.let { old -> runCatching { durationGuardPlayer?.removeListener(old) } }
        durationGuard = null
        if (!durationGuardEnabled || song in durationVerified) return false
        val source = currentSource
        if (!isProviderSource(source)) return false
        val providerKey = providerKeyFromSource(source) ?: return false
        val wantMs = expectedDurationMs(song) ?: return false
        if ((providerBlocklist[song]?.size ?: 0) >= 3) return false

        val listener = object : androidx.media3.common.Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state != androidx.media3.common.Player.STATE_READY) return
                p.removeListener(this)
                if (durationGuard === this) durationGuard = null
                if (currentRequest != song || player !== p) return
                val actual = p.duration
                if (actual <= 0L || actual == androidx.media3.common.C.TIME_UNSET) {
                    p.playWhenReady = playWhenResolved
                    return
                }
                val tolerance = if (song in approxDurationQueries) maxOf(8_000L, wantMs / 25) else maxOf(3_000L, wantMs / 100)
                if (abs(actual - wantMs) <= tolerance) {
                    durationVerified.add(song)
                    logResolution("✓ duration verified: ${actual / 1000}s vs ${wantMs / 1000}s ($source)")
                    p.playWhenReady = playWhenResolved
                    return
                }
                logResolution("✗ $source rejected: stream lasts ${actual / 1000}s, track is ${wantMs / 1000}s (different version)")
                Log.w(TAG, "duration guard: $source gave ${actual}ms, expected ${wantMs}ms for $song — switching provider")
                providerBlocklist.merge(song, setOf(providerKey)) { old, new -> old + new }
                invalidateResolvedStream(song)
                playSong(song, ctx, currentMediaId, isRecovery = true)
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                p.removeListener(this)
                if (durationGuard === this) durationGuard = null
                p.playWhenReady = playWhenResolved
            }
        }
        durationGuard = listener
        durationGuardPlayer = p
        p.addListener(listener)
        return true
    }

    /**
     * The matcher changed: streams cached by the previous version (disk cache, resolved video
     * ids, ExoPlayer media cache) may point at the wrong recording. Purge them once.
     */
    @Volatile private var legacyPurgeChecked = false

    private fun purgeLegacyMatchCachesOnce(ctx: Context) {
        if (legacyPurgeChecked) return
        val prefs = ctx.getSharedPreferences("spotui_matcher", Context.MODE_PRIVATE)
        legacyPurgeChecked = true
        if (prefs.getBoolean(MATCH_PURGE_KEY, false)) return
        prefs.edit().putBoolean(MATCH_PURGE_KEY, true).apply()
        runCatching {
            com.music.spotui.data.preferences.clearAllCachedStreams(ctx)
            com.music.spotui.data.preferences.clearAllResolvedVideos(ctx)
            mediaCache?.keys?.forEach { key -> runCatching { mediaCache?.removeResource(key) } }
        }.onFailure { Log.w(TAG, "legacy match cache purge failed", it) }
    }

    fun playSong(song: String, context: Context, mediaId: String? = null, isRecovery: Boolean = false) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            onPlayerThread { playSong(song, context.applicationContext, mediaId, isRecovery) }
            return
        }
        if(isRecovery && com.music.spotui.sync.CloudPlayback.remotePlaying()!=null)return
        if(!isRecovery && com.music.spotui.sync.CloudPlayback.route("select",if(restoreQuery==song)restorePositionMs else 0L))return
        if (!isRecovery) com.music.spotui.data.preferences.markPlaybackActivity(context)
        if (!isRecovery || currentRequest != song || startupTapAtMs == 0L) {
            startupTapAtMs = android.os.SystemClock.elapsedRealtime()
        }
        com.music.spotui.data.preferences.PodcastResumeStore.flush(context)
        // Mark-as-seen suppresses the CURRENT listening session only. Explicit
        // playback of the same YouTube ID starts a new listening session.
        // Transient network recovery must never remove the suppression.
        if (!isRecovery) {
            com.music.spotui.data.preferences.PodcastResumeStore.beginNewListening(context, song)
        }
        // Never route the new local track's controls to an unrelated Spotify Web session.
        // A paused Spotify web track still owns its commands until a new track is selected.
        val leavingWebPlayback = spotifyWebPlaybackSelected
        if (leavingWebPlayback) ListeningRecorder.sample(context.applicationContext, false, SpotifyWebPlayer.durationMs)
        spotifyWebPlaybackSelected = false
        if (leavingWebPlayback) runCatching { SpotifyWebPlayer.pause() }
        if (pendingSeekQuery != song) { pendingSeekQuery = null; pendingSeekMs = 0L }
        if (!isRecovery) {
            stablePositionQuery = null
            stablePositionMs = 0L
        }
        videoMetadataWarmupJob?.cancel()
        videoMetadataWarmupId = null
        val requestGeneration = playbackGeneration.incrementAndGet()
        // The outgoing player may remain ENDED until a new source is ready.
        // Its watcher must never advance the incoming queue entry after a miss.
        positionWatchJob?.cancel()
        if (!isRecovery) retriedEarlyEnd = false
        // A newly selected item must not inherit a prepared A/V source from the
        // previous session (including when the same episode is explicitly restarted).
        podcastOriginalAudioItem = null
        podcastAvPlayer = null
        podcastAvQuery = null
        val appContext = context.applicationContext
        appCtx = appContext
        purgeLegacyMatchCachesOnce(appContext)
        cancelCurrentFill()
        foregroundPlaybackJob?.cancel()
        musicReserve = null
        currentRequest = song
        if (!com.music.spotui.data.preferences.PodcastResumeStore.isEpisode(song)) skipWindow.select(song)
        // Release the outgoing podcast's decoder before any new source lookup.
        com.music.spotui.ui.screens.PodcastVideoSession.stopIfDifferent(
            song.takeIf { it.startsWith("yt_ep:") }?.removePrefix("yt_ep:")?.substringBefore('|'))
        if (song in activeQueueWrites) prefetchJobs[song]?.cancel()
        // Keep the target's in-flight preload so the tap can join it. Stop unrelated
        // speculative work before starting the foreground request.
        prefetchJobs.entries.filter { it.key != song }.forEach { it.value.cancel() }
        // Read the live queue after preparation: a captured window can be stale
        // if the user adds or reorders tracks while the current stream resolves.
        val startPrefetch: () -> Unit = { refreshQueuePreload(appContext) }
        val resolvedMediaId = mediaId ?: boundState?.queue?.value?.firstOrNull { it.url == song }?.let { "song/${it.id}" }
        ?: boundState?.songId?.value?.let { if (it != 0) "song/$it" else null }
        currentMediaId = resolvedMediaId

        val matchTrack = boundState?.queue?.value?.firstOrNull { it.url == song }
            ?: (resolvedMediaId?.removePrefix("song/")?.toIntOrNull())?.let { id ->
                boundState?.queue?.value?.firstOrNull { it.id == id }
            }
        matchTrack?.let { track ->
            if (track.title.isNotBlank()) metaTitle = track.title
            if (track.singer.isNotBlank()) metaArtist = track.singer
            metaCover = track.coverUri
        }

        if (!isRecovery) {
            ListeningRecorder.sample(appContext, player?.isPlaying == true, player?.duration ?: 0L)
            if (matchTrack != null) ListeningRecorder.begin(matchTrack)
            else ListeningRecorder.begin(com.music.spotui.data.entity.SongsModel(
                id = 0, title = "", singer = "", album = "", coverUri = "", url = song
            ))
        }
        playWhenResolved = true
        playbackResolving = true // do this BEFORE pausing the outgoing player
        searchBroker.playbackChanged()
        boundState?.updateResolveError(null)
        publishPlaybackIntent()
        boundState?.setSongUrl(song)
        cancelCrossfade()
        runCatching {
            ensurePlayer(appContext)
            if (player?.playbackState != ExoPlayer.STATE_ENDED) {
                player?.pause()
            }
        }

        // A complete download is the first playback source for this recording.
        val manualOverride = if (song.startsWith("yt_ep:")) null else alternativeStreamForPlayback(song, appContext)
        if (manualOverride != null && SpotifyWebPlayer.isPlaying) {
            // Switching from Spotify Web Playback to a user-supplied source must
            // silence the old engine before the ExoPlayer version starts.
            SpotifyWebPlayer.pause()
        }
        val immediateDownloadedPath = if (sharedManualLink(song, appContext)) null else com.music.spotui.data.preferences.downloadedPathForQuery(
            appContext, song, matchTrack?.id, matchTrack?.spotifyTrackId.orEmpty())
        if (immediateDownloadedPath != null && java.io.File(immediateDownloadedPath).isFile) {
            com.music.spotui.ui.screens.PodcastVideoSession.stopIfDifferent(null)
            boundState?.updateResolveError(null)
            runCatching {
                ensurePlayer(appContext)
                player?.pause()
                currentSource = "Downloaded"
                currentQuality = immediateDownloadedPath.substringAfterLast('.', "").uppercase()
                val localUri = android.net.Uri.fromFile(java.io.File(immediateDownloadedPath))
                prepareNormalization(currentPlayerNormalizer, song, localUri.toString())
                // Supply the resume position before preparation, avoiding a second seek.
                val startAt = if (pendingSeekQuery == song) pendingSeekMs
                    else if (song == restoreQuery) restorePositionMs else 0L
                val item = buildMediaItem(localUri.toString(), streamMimeType(localUri.toString()), song)
                if (startAt > 0L) player?.setMediaItem(item, startAt)
                else player?.setMediaItem(item)
                player?.prepare()
                if (pendingSeekQuery == song) pendingSeekQuery = null
                if (song == restoreQuery) {
                    restoreQuery = null
                    restorePositionMs = 0L
                }
                if (ensurePlaybackFocus(appContext)) {
                    player?.play()
                } else {
                    playWhenResolved = false
                    player?.playWhenReady = false
                }
                loadedQuery = song
                cachedPositionMs = 0L
            }.onFailure {
                Log.w(TAG, "Could not open downloaded audio", it)
                boundState?.updateResolveError("No se pudo abrir la descarga. Prueba a descargarla de nuevo.")
            }
            playbackResolving = false
            publishPlaybackIntent()
            startPositionWatch()
            boundState?.updateResolveDetailNote("Source: Downloaded Local File • Format: $currentQuality")
            updateResolveStatus(false)
            startPrefetch()
            return
        }

        if (song.startsWith("episode:")) {
            val episodeId = song.removePrefix("episode:")
            if (SpotifyWebPlayer.canPlay) {
                runCatching { player?.pause() }
                // WebView-based playback manages its own audio focus; do not
                // hold an ExoPlayer-session request while switching engines.
                releasePlaybackFocus()
                currentSource = "Spotify"
                currentQuality = ""
                updateResolveStatus(true, "Loading Spotify episode...")
                playbackResolving = false
                publishPlaybackIntent()
                spotifyWebPlaybackSelected = true
                SpotifyWebPlayer.playEpisode(episodeId)
                startPositionWatch()
                scope.launch {
                    delay(1500)
                    updateResolveStatus(false)
                }
                return
            }
            // Spotify episode IDs have no playable YouTube video identity.
            // Guessing a musical recording from its title is not an acceptable fallback.
            playbackResolving = false
            publishPlaybackIntent()
            playWhenResolved = false
            boundState?.updateResolveError("Este episodio de Spotify necesita reproducción web de Spotify")
            updateResolveStatus(false)
            return
        }

        if (!song.startsWith("yt_ep:") && webPlayerEnabled &&
            // Manual source overrides must win over Spotify Web Playback too.
            manualOverride == null &&
            com.music.spotui.data.preferences.isWebPlaybackEnabled(appContext) &&
            SpotifyWebPlayer.canPlay
        ) {
            val spotifyId = trackIdRegistry[song] ?: spotifyTrackIdForPlayback(song)
            if (spotifyId != null) {
                runCatching { player?.pause() }
                releasePlaybackFocus()
                currentSource = "Spotify"
                currentQuality = ""
                updateResolveStatus(true, "Loading Spotify track...")
                playbackResolving = false
                publishPlaybackIntent()
                spotifyWebPlaybackSelected = true
                SpotifyWebPlayer.play(spotifyId)
                startPositionWatch()
                scope.launch {
                    delay(1500)
                    updateResolveStatus(false)
                }
                return
            }
            Log.w(TAG, "web playback on but no Spotify id for query: $song — using fallback engine")
        }
        if (!ensurePlaybackFocus(appContext)) {
            // The request may be disallowed while backgrounded (API 35+).
            // Never start unowned audio; a subsequent explicit Play can retry.
            playWhenResolved = false
            boundState?.updatePlayingState(false)
        }
        val requestWakeTag = "spotui:playSong:$requestGeneration"
        acquireWakeLock(appContext, requestWakeTag, 60_000L)
        foregroundPlaybackJob = scope.launch {
            try {
                val streamUrl = resolveStreamUrl(song, appContext, forPlayback = true) ?: run {
                    withContext(Dispatchers.Main) {
                        if (playbackGeneration.get() == requestGeneration) {
                            finishFailedPlayback(song, boundState?.resolveError?.value)
                        }
                    }
                    return@launch
                }
                if (currentRequest != song || playbackGeneration.get() != requestGeneration) {
                    return@launch
                }
                // Built off the main thread (artwork lookup / cache key) so the UI thread only swaps items.
                val mediaItem = buildMediaItem(streamUrl, streamMimeType(streamUrl), song)
                withContext(Dispatchers.Main) {
                    if (currentRequest != song || playbackGeneration.get() != requestGeneration) {
                        return@withContext
                    }
                    ensurePlayer(appContext)
                    val p = player ?: return@withContext
                    prepareNormalization(currentPlayerNormalizer, song, streamUrl)
                    // Set the resume position BEFORE prepare. The previous
                    // prepare-at-zero + seek could open a large podcast stream
                    // twice, wasting its first range request and extractor work.
                    val startAt = if (pendingSeekQuery == song) pendingSeekMs
                        else if (song == restoreQuery) restorePositionMs else 0L
                    if (startAt > 0L) p.setMediaItem(mediaItem, startAt)
                    else p.setMediaItem(mediaItem)
                    p.prepare()
                    if (pendingSeekQuery == song) pendingSeekQuery = null
                    restoreQuery = null
                    // Lossless providers do their own (unseen) matching: hold playback until the
                    // stream's real duration confirms it is the recording we asked for.
                    val guarded = armDurationGuard(p, song, appContext)
                    p.playWhenReady = playWhenResolved && !pausedForTransientFocusLoss && !guarded
                    loadedQuery = song
                    playbackResolving = false
                    publishPlaybackIntent()
                    updateResolveStatus(false)
                }
                releaseWakeLock(requestWakeTag)
                startPrefetch()
                startPositionWatch()
            } catch (e: kotlinx.coroutines.CancellationException) {
                currentCoroutineContext().ensureActive()
                withContext(Dispatchers.Main) {
                    if (playbackGeneration.get() == requestGeneration && playbackResolving)
                        finishFailedPlayback(song, "Se interrumpió la búsqueda de audio. Pulsa reproducir para reintentar.")
                }
            } catch (e: Exception) {
                if (playbackGeneration.get() != requestGeneration) return@launch
                Log.e(TAG, "playSong failed for query: $song", e)
                withContext(Dispatchers.Main) {
                    if (playbackGeneration.get() == requestGeneration) finishFailedPlayback(song, null)
                }
            } finally {
                releaseWakeLock(requestWakeTag)
            }
        }
    }

    private fun buildMediaItem(streamUrl: String, mimeType: String? = null, songQuery: String = ""): MediaItem {
        val metadataBuilder = androidx.media3.common.MediaMetadata.Builder()
            .setTitle(metaTitle)
            .setArtist(metaArtist)
        val ctx = appCtx ?: com.music.spotui.MyApplication.instance
        val localSource = streamUrl.startsWith("file:") || streamUrl.startsWith("content:") || streamUrl.startsWith("/")
        if (localSource) {
            com.music.spotui.util.ArtworkHelper.attachArtwork(
                metadataBuilder, ctx, metaCover, currentMediaId, streamUrl, allowBlockingLookup = false,
            )
        } else {
            metadataBuilder.setArtworkUri(com.music.spotui.util.ArtworkContentProvider.browseArtworkUri(ctx, metaCover))
        }
        val metadata = metadataBuilder.build()
        val query = songQuery.ifBlank { currentRequest }
        val stableKey = playbackCacheKey(query, streamUrl)
        if (streamUrl.startsWith("http")) temporaryAudio.register(query, stableKey)

        return MediaItem.Builder()
            .apply { currentMediaId?.let { setMediaId(it) } }
            .setUri(streamUrl)
            .setCustomCacheKey(stableKey)
            .apply { if (mimeType != null) setMimeType(mimeType) }
            .setMediaMetadata(metadata)
            .build()
    }

    private fun playbackCacheKey(query: String, url: String): String {
        val spotifyId = (trackIdRegistry[query] ?: spotifyTrackIdForPlayback(query))
            ?.takeIf { it.matches(Regex("[A-Za-z0-9]{22}")) }
        return com.music.spotui.audio.LosslessCacheKeyFactory.buildCacheKey(spotifyId, url)
    }

    private fun streamMimeType(streamUrl: String): String? {
        val bare = streamUrl.substringBefore('?').lowercase()
        val query = streamUrl.substringAfter('?', "")
        val mimeParam = query.split('&')
            .firstOrNull { it.startsWith("mime=", ignoreCase = true) }
            ?.substringAfter('=')
            ?.lowercase()
            ?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrNull() }

        return when {
            streamUrl.startsWith("deezer://") ->
                if (streamUrl.contains("fmt=flac")) androidx.media3.common.MimeTypes.AUDIO_FLAC
                else androidx.media3.common.MimeTypes.AUDIO_MPEG
            mimeParam != null -> when {
                mimeParam.contains("audio/webm") || mimeParam.contains("webm") -> androidx.media3.common.MimeTypes.AUDIO_WEBM
                mimeParam.contains("audio/mp4") || mimeParam.contains("mp4") || mimeParam.contains("m4a") -> androidx.media3.common.MimeTypes.AUDIO_MP4
                mimeParam.contains("audio/mpeg") || mimeParam.contains("mp3") -> androidx.media3.common.MimeTypes.AUDIO_MPEG
                mimeParam.contains("audio/flac") || mimeParam.contains("flac") -> androidx.media3.common.MimeTypes.AUDIO_FLAC
                else -> null
            }
            streamUrl.startsWith("data:application/dash+xml") ||
                    bare.endsWith(".mpd") || streamUrl.contains("manifest.tidal.com") || streamUrl.contains("/manifests/") ->
                androidx.media3.common.MimeTypes.APPLICATION_MPD
            bare.endsWith(".flac") || currentSource.startsWith("Lossless") ->
                androidx.media3.common.MimeTypes.AUDIO_FLAC
            bare.endsWith(".webm") -> androidx.media3.common.MimeTypes.AUDIO_WEBM
            bare.endsWith(".mp4") || bare.endsWith(".m4a") -> androidx.media3.common.MimeTypes.AUDIO_MP4
            bare.endsWith(".mp3") -> androidx.media3.common.MimeTypes.AUDIO_MPEG
            else -> null
        }
    }

    private val temporaryAudio = com.music.spotui.audio.TemporaryAudioWindow()
    private val pruneMutex = kotlinx.coroutines.sync.Mutex()
    private val writingKeys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun pruneTemporaryAudio() {
        val ctx = appCtx ?: com.music.spotui.MyApplication.instance
        scope.launch {
            // Let a queue edit, player transition and its cancelled writers settle.
            delay(450L)
            pruneMutex.withLock {
                val cache = mediaCache ?: return@withLock
                if (clearingPlaybackCache) return@withLock
                val keep = prefetchTargets + listOfNotNull(currentRequest.takeIf { it.isNotBlank() },
                    visiblePreloadTarget, pendingCrossfadeSong?.url)
                val retired = temporaryAudio.prune(keep)
                // Persist only cache keys so an interrupted process cannot strand temporary audio.
                val prefs = ctx.getSharedPreferences("temporary_audio_keys", Context.MODE_PRIVATE)
                val tracked = prefs.getStringSet("keys", emptySet()).orEmpty()
                val remaining = (tracked + retired + temporaryAudio.keys()).toMutableSet()
                for (key in remaining.toList()) {
                    if (key in writingKeys || key in temporaryAudio.keys()) continue
                    try {
                        cache.removeResource(key)
                        remaining.remove(key)
                    } catch (failure: Exception) {
                        Log.d(TAG, "Temporary audio cleanup deferred", failure)
                    }
                }
                if (tracked != remaining) prefs.edit().putStringSet("keys", remaining).apply()
            }
        }
    }

    private fun discardTemporaryAudio() {
        temporaryAudio.stopped()
        visiblePreloadTarget = null
        prefetchTargets = emptySet()
        queueSearchRounds.clear()
        preloadStates.value = emptyMap()
        prefetchJobs.values.forEach { it.cancel() }
        pruneTemporaryAudio()
    }

    private val prefetchJobs = java.util.concurrent.ConcurrentHashMap<String, Job>()
    private val preloadPipeline = PlaybackPreloadPipeline()
    private val prefetchInFlight = java.util.concurrent.ConcurrentHashMap<String, PreloadTurn>()
    private val preloadLock = Any()
    @Volatile private var prefetchTargets: Set<String> = emptySet()
    // One additional visible-row request while the queue is active. It uses
    // the same matcher, resolution semaphore, readiness and network policy.
    @Volatile private var visiblePreloadTarget: String? = null
    internal data class PreloadStatus(
        val bytes: Long = 0, val target: Long = 0, val state: String = "Waiting",
        val length: Long = 0, val cacheKey: String? = null,
    )
    private val preloadStates=kotlinx.coroutines.flow.MutableStateFlow<Map<String,PreloadStatus>>(emptyMap())
    internal val preloadStatus=preloadStates.asStateFlow()
    private val resolvedLengths=java.util.concurrent.ConcurrentHashMap<String,Long>()
    fun prioritizePodcastVideo() {
        if (!currentRequest.startsWith("yt_ep:")) return
        prefetchJobs.values.forEach { it.cancel() }
    }
    fun refreshQueuePreload(context:Context) {
        // A delayed refresh from the previous position watch must not refill a stopped queue.
        if (currentRequest.isBlank()) return
        if(!com.music.spotui.data.preferences.isPreloadEnabled(context) ||
            com.music.spotui.data.preferences.isPreloadWifiOnly(context) &&
            (context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).isActiveNetworkMetered) {
            cancelCurrentFill()
            queueSearchRounds.clear()
            prefetchTargets=emptySet();prefetchJobs.values.forEach {it.cancel()};preloadStates.value=emptyMap()
            visiblePreloadTarget = null
            pruneTemporaryAudio()
            return
        }
        val queue=boundState?.queue?.value.orEmpty()
        val cursor=boundState?.currentQueueIndex() ?: -1
        prefetchList(com.music.spotui.audio.QueuePreloadPolicy.next(queue.map {it.url},cursor,
            com.music.spotui.data.preferences.getPreloadSongCount(context)),context)
    }

    fun registerTracksForResolution(songs: List<com.music.spotui.data.entity.SongsModel>, context: Context? = appCtx) {
        context?.let {
            val overrides = com.music.spotui.data.preferences.CustomMetadataPref.getAllOverrides(it)
            songs.forEach { song ->
                if (com.music.spotui.data.preferences.CustomMetadataPref.preferredOverride(song,overrides) != null) {
                    editedMatchQueries.add(song.url)
                } else {
                    editedMatchQueries.remove(song.url)
                }
            }
        }
        // Keep the original pass order (duplicate queries may have different IDs).
        // Avoid allocating five lists of pairs and a filtered copy of a large queue.
        songs.forEach { registerLossless(it.url, it.spotifyTrackId) }
        songs.forEach { registerAlternativeKeys(it.url, com.music.spotui.data.preferences.alternativeStreamKey(it)) }
        songs.forEach { registerExplicit(it.url, it.explicit) }
        songs.forEach { registerDuration(it.url, it.durationMs) }
        songs.forEach { registerMetadata(it.url, TrackMatchMetadata(it.title, it.singer, it.album)) }
    }

    // Called under preloadLock. Jobs wait for one another only on the IO dispatcher.
    private fun prefetchInternal(
        song: String, context: Context, listed: Boolean, earlier: List<PreloadTurn> = emptyList(), previous: String? = null,
    ): PreloadTurn? {
        if (song.isBlank() || clearingPlaybackCache) return null
        val appContext = context.applicationContext
        if (webPlaybackActive()) return null
        if (!com.music.spotui.data.preferences.isPreloadEnabled(appContext)) return null
        if(com.music.spotui.data.preferences.isPreloadWifiOnly(appContext) &&
            (appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).isActiveNetworkMetered)return null
        val existing = prefetchJobs[song]
        if (existing?.isActive == true) prefetchInFlight[song]?.let { return it }
        val turn = PreloadTurn()
        prefetchInFlight[song] = turn
        val work = scope.launch(start = CoroutineStart.LAZY) {
            try {
                // Wait outside both pipeline permits. A new queue cancels the changed suffix.
                if (previous != null && !song.startsWith("yt_ep:")) {
                    earlier.lastOrNull()?.started?.await()?.let { start ->
                        val due = start + PreloadTurn.cooldown(expectedDurationMs(previous))
                        kotlinx.coroutines.delay((due - System.nanoTime() / 1_000_000L).coerceAtLeast(0L))
                    }
                }
                // Recheck actual disk coverage after eviction, not just the last progress event.
                val ready = preloadStates.value[song]
                if (ready?.state == "Ready" && ready.target > 0 && ready.cacheKey != null) {
                    if (cachedQueueAudio(song, appContext)?.key == ready.cacheKey) return@launch
                }
                fun eligible() = song != currentRequest && (!listed || song in prefetchTargets) &&
                    !clearingPlaybackCache && !webPlaybackActive() &&
                    com.music.spotui.data.preferences.isPreloadEnabled(appContext) &&
                    (!com.music.spotui.data.preferences.isPreloadWifiOnly(appContext) ||
                        !(appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).isActiveNetworkMetered)
                var round = 0
                val emptyReads = EmptyPreloadReads()
                var reason = "búsqueda"
                var selectedInput: PreparedMatchInput? = null
                preloadPipeline.prepare(resolve = {
                    if (!eligible()) return@prepare null
                    if (!isNetworkAvailable(appContext) && round > 0) {
                        reason = "sin conexión"
                        return@prepare null
                    }
                    reason = "esperando al reproductor"
                    if (listed) preloadStates.update { states ->
                        val status = states[song]
                        if (status == null) states else states + (song to status.copy(state = "Resolviendo enlace"))
                    }
                    // Prioritize the current track. Prefetch is never allowed to
                    // compete with stream resolution during a cold start/transition.
                    if (playbackResolving) kotlinx.coroutines.delay(200L)
                    withTimeoutOrNull(10_000L) {
                        while (playbackResolving) kotlinx.coroutines.delay(200L)
                    }
                    if (playbackResolving) return@prepare null
                    // The queue may have moved on while we waited for a slot.
                    if (listed && song !in prefetchTargets) return@prepare null
                    currentCoroutineContext().ensureActive()
                    // Source resolution can consume the same scarce YouTube connections
                    // as the first audio bytes. Do not even start it until the
                    // foreground track is genuinely READY (not merely queued).
                    if (!awaitCurrentPlaybackReady(headroomMs = 8_000, lookup = song.takeIf { isNextMusic(it) })) return@prepare null
                    turn.markStarted()
                    reason = "resolución del enlace"
                    val wakeTag = "spotui:prefetch:" + System.identityHashCode(turn)
                    acquireWakeLock(appContext, wakeTag, 30_000L)
                    try {
                        // Don't repeatedly cancel a slow first lookup at exactly the same point.
                        val resolved = withTimeoutOrNull(if (round == 0 && !isNextMusic(song)) 12_000L else 30_000L) {
                            try {
                                resolveStreamUrl(song, appContext, forPlayback = false, queueLookup = listed, speculative = listed)?.also {
                                    selectedInput = queueInput(song, appContext)
                                }
                            }
                            catch (cancelled: CancellationException) {
                                // A cancelled shared lookup can be retried, a removed queue entry cannot.
                                currentCoroutineContext().ensureActive()
                                null
                            }
                            catch (failure: Exception) { Log.d(TAG, "Preload resolution failed", failure); null }
                        }
                        if (resolved == null && searchRecovery.remainingMs() > 0) reason = searchRecovery.lastResponse
                        resolved
                    } finally {
                        releaseWakeLock(wakeTag)
                    }
                }, retryResolution = {
                    // Music retries belong to keepPending, not an inner retry loop.
                    com.music.spotui.data.preferences.PodcastResumeStore.isEpisode(song) &&
                        song in prefetchTargets && eligible() && !playbackResolving &&
                        !isNextMusic(song) && !searchRecovery.deferPreload() && isNetworkAvailable(appContext)
                },
                    turn = turn, earlier = earlier,
                    nextInQueue = { song == prefetchTargets.firstOrNull() && isNetworkAvailable(appContext) },
                    keepPending = {
                        listed && playWhenResolved && eligible() && !song.startsWith("sync_pending:") &&
                            !com.music.spotui.data.preferences.PodcastResumeStore.isEpisode(song)
                    },
                    onRetry = { waitMs ->
                        round++
                        if (song == prefetchTargets.firstOrNull()) {
                            recordAudioIncident("Precarga siguiente · " + reason + " · reintento " + round +
                                " en " + waitMs / 1000 + " s")
                        }
                        preloadStates.update { states ->
                            val old = states[song]
                            if (old == null) states else states + (song to old.copy(
                                state = "Reintento " + round + " en " + waitMs / 1000 + " s · " + reason))
                        }
                    },
                    beforeCompleteCache = {
                    reason = "esperando al reproductor"
                    eligible() && awaitCurrentPlaybackReady(headroomMs = 90_000, nextWrite = song.takeIf { isNextMusic(it) })
                }, cache = { url ->
                    if (!eligible()) PreloadWrite.DONE
                    else {
                        reason = "descarga parcial"
                        val outcome = cacheQueuedTrack(url, appContext, song, emptyReads, selectedInput) { reason = it }
                        if (outcome == PreloadWrite.RENEW) reason = "renovar enlace · " + reason
                        // A visible row can join the queue while its speculative lookup is running.
                        if (song in prefetchTargets) outcome else PreloadWrite.DONE
                    }
                })
            } finally { turn.finish() }
        }
        prefetchJobs[song] = work
        work.invokeOnCompletion {
            turn.finish()
            prefetchInFlight.remove(song, turn)
            prefetchJobs.remove(song, work)
        }
        work.start()
        return turn
    }

    /** Don't start heavy preloading while the current song is still buffering its first bytes. */
    @Volatile private var currentFill: Job? = null
    @Volatile private var cachedMusicKey: String? = null

    private fun cancelCurrentFill() {
        currentFill?.cancel()
        cachedMusicKey = null
    }

    private fun remoteMusicKey(p: ExoPlayer): String? {
        val media = p.currentMediaItem?.localConfiguration ?: return null
        if (media.uri.scheme != "https" && media.uri.scheme != "http") return null
        if (com.music.spotui.data.preferences.PodcastResumeStore.isEpisode(currentRequest)) return null
        return media.customCacheKey
    }

    private fun musicLength(cache: androidx.media3.datasource.cache.Cache, key: String, uri: android.net.Uri): Long =
        androidx.media3.datasource.cache.ContentMetadata.getContentLength(cache.getContentMetadata(key))
            .takeIf { it > 0 } ?: uri.getQueryParameter("clen")?.toLongOrNull() ?: -1L

    private fun musicPreloadAllowed(ctx: Context) =
        !clearingPlaybackCache && com.music.spotui.data.preferences.isPreloadEnabled(ctx) &&
            (!com.music.spotui.data.preferences.isPreloadWifiOnly(ctx) ||
                !(ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).isActiveNetworkMetered)

    // ExoPlayer owns one continuous read. Repair holes only after the player
    // stops loading, with a bounded wait if it still owns an open cache span.
    private fun fillCurrentMusic(p: ExoPlayer) {
        val ctx = appCtx ?: return
        val key = remoteMusicKey(p) ?: return
        val uri = p.currentMediaItem?.localConfiguration?.uri ?: return
        if (!musicPreloadAllowed(ctx)) return
        cancelCurrentFill()
        currentFill = scope.launch {
            try {
                withTimeoutOrNull(60_000L) { repairCurrentMusic(p, ctx, key, uri) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.d(TAG, "Skipping unavailable temporary audio cache", failure)
            }
        }
        currentFill?.invokeOnCompletion { if (it != null) pruneTemporaryAudio() }
    }

    private suspend fun repairCurrentMusic(p: ExoPlayer, ctx: Context, key: String, uri: android.net.Uri) {
        val cache = mediaCache(ctx)
        var attempts = 0
        while (currentCoroutineContext().isActive && attempts < 3) {
            val canFill = withContext(Dispatchers.Main) {
                if (p !== player || p.currentMediaItem?.localConfiguration?.uri != uri ||
                    !p.playWhenReady || clearingPlaybackCache || p.playbackState == ExoPlayer.STATE_ENDED)
                    throw CancellationException()
                !p.isLoading && (p.bufferedPosition - p.currentPosition >= 15_000L ||
                    p.duration > 0 && p.bufferedPosition >= p.duration)
            }
            val size = musicLength(cache, key, uri)
            if (size > 0 && cache.isCached(key, 0, size)) {
                withContext(Dispatchers.Main) {
                    if (p === player && remoteMusicKey(p) == key) cachedMusicKey = key
                }
                return
            }
            if (!canFill) {
                delay(500)
                continue
            }
            if (size !in 1L..com.music.spotui.audio.QueuePreloadPolicy.MAX_TRACK_BYTES ||
                !musicPreloadAllowed(ctx)) return
            val source = cacheDataSourceFactory(ctx, queued = true)
                .setFlags(androidx.media3.datasource.cache.CacheDataSource.FLAG_BLOCK_ON_CACHE)
                .createDataSource()
            val spec = androidx.media3.datasource.DataSpec.Builder()
                .setUri(uri).setKey(key).setLength(size).build()
            val writer = androidx.media3.datasource.cache.CacheWriter(source, spec, null, null)
            if (!writingKeys.add(key)) return
            try {
                withTimeoutOrNull(8_000L) {
                    kotlinx.coroutines.runInterruptible(Dispatchers.IO) { writer.cache() }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.d(TAG, "Current music cache repair interrupted", failure)
            } finally {
                writer.cancel()
                runCatching { source.close() }
                writingKeys.remove(key)
            }
            if (!cache.isCached(key, 0, size)) delay(500L * ++attempts)
        }
    }

    private suspend fun awaitCurrentPlaybackReady(timeoutMs: Long = 60_000L, headroomMs: Long = 15_000L, lookup: String? = null, nextWrite: String? = null): Boolean =
        withTimeoutOrNull(timeoutMs) {
            while (true) {
                val ready = withContext(Dispatchers.Main) {
                    if (currentRequest.startsWith("yt_ep:") && com.music.spotui.ui.screens.PodcastVideoSession.videoVisible)
                        return@withContext false
                    val p = player
                    val state = p?.playbackState
                    val hasActiveMedia = p?.currentMediaItem != null &&
                        state != androidx.media3.common.Player.STATE_IDLE && state != androidx.media3.common.Player.STATE_ENDED
                    com.music.spotui.audio.PlaybackLoadingPolicy.canPreload(
                        playbackResolving, hasActiveMedia, state == androidx.media3.common.Player.STATE_READY
                    ) && (!hasActiveMedia || p == null || run {
                        val key = remoteMusicKey(p)
                        (key != null && com.music.spotui.audio.QueuePreloadPolicy.canWriteNext(
                            nextWrite, prefetchTargets.firstOrNull(), p.bufferedPosition, p.currentPosition, p.duration
                        )) || (key != null && com.music.spotui.audio.QueuePreloadPolicy.canResolveNext(
                            lookup, prefetchTargets.firstOrNull(), p.bufferedPosition, p.currentPosition, headroomMs
                        )) || com.music.spotui.audio.QueuePreloadPolicy.canStartQueue(
                            key != null, p.duration, p.currentPosition, p.bufferedPosition, headroomMs,
                            cached = key != null && cachedMusicKey == key,
                            filling = currentFill?.isActive == true
                        )
                    })
                }
                if (ready) return@withTimeoutOrNull true
                delay(200L)
            }
            @Suppress("UNREACHABLE_CODE")
            false
        } ?: false

    private fun prefetchList(songs: List<String>, context: Context, count: Int = 5) = synchronized(preloadLock) {
        val targetSongs = songs.asSequence().filter {it.isNotBlank() && it!=currentRequest}.distinct()
            .take(com.music.spotui.data.preferences.getPreloadSongCount(context).coerceAtMost(count)).toList()
        val oldOrder = prefetchTargets.toList()
        val unchanged = oldOrder.zip(targetSongs).takeWhile { (a, b) -> a == b }.size
        // Only the unchanged prefix can keep its old dependencies. In particular,
        // moving C before B must not leave C waiting on B or reuse a speculative job.
        if (oldOrder != targetSongs) {
            visiblePreloadTarget = null
            val keep = targetSongs.take(unchanged)
            prefetchJobs.forEach { (query, job) ->
                if (query !in keep && query != currentRequest) job.cancel()
            }
        }
        prefetchTargets = targetSongs.toSet()
        queueSearchRounds.retain(prefetchTargets + currentRequest)
        if (oldOrder != targetSongs) pruneTemporaryAudio() // Release removed tracks after writers close.
        preloadStates.update { previous ->
            prefetchTargets.associateWith { previous[it] ?: PreloadStatus() }
        }
        if (targetSongs.isNotEmpty()) {
            Log.d(TAG, "Preloading next ${targetSongs.size} songs in queue: $targetSongs")
            val turns = mutableListOf<PreloadTurn>()
            targetSongs.forEachIndexed { index, songUrl ->
                prefetchInternal(songUrl, context, listed = true, earlier = turns.toList(), previous = targetSongs.getOrNull(index - 1))?.let(turns::add)
            }
        }
    }

    /** A settled screen may warm one row independently of the active queue. */
    fun prefetchVisible(songs: List<String>, context: Context) {
        if (!com.music.spotui.ui.notification.ManualPlaybackRun.visible ||
            !com.music.spotui.data.preferences.useSongLinks(context)) return
        val nextVisible = if (com.music.spotui.data.preferences.getPreloadSongCount(context) > 0) {
            songs.firstOrNull { it.isNotBlank() && it != currentRequest && it !in prefetchTargets }
        } else null
        if (nextVisible != visiblePreloadTarget) {
            releaseVisiblePreload()
            visiblePreloadTarget = nextVisible
        }
        synchronized(preloadLock) {
            if (nextVisible != null && nextVisible !in prefetchTargets &&
                prefetchTargets.none { prefetchJobs[it]?.isActive == true }) {
                prefetchInternal(nextVisible, context, listed = false)
            }
        }
    }

    fun releaseVisiblePreload() {
        val oldVisible = visiblePreloadTarget ?: return
        visiblePreloadTarget = null
        if (oldVisible != currentRequest && oldVisible !in prefetchTargets) prefetchJobs[oldVisible]?.cancel()
        pruneTemporaryAudio()
    }


    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Volatile private var mediaCache: androidx.media3.datasource.cache.SimpleCache? = null

    private fun mediaCache(context: Context): androidx.media3.datasource.cache.SimpleCache =
        mediaCache ?: synchronized(this) {
            mediaCache ?: androidx.media3.datasource.cache.SimpleCache(
                java.io.File(context.cacheDir, "media"),
                androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor(256L * 1024 * 1024),
                androidx.media3.database.StandaloneDatabaseProvider(context),
            ).also { mediaCache = it }
        }

    private fun cacheDataSourceFactory(context: Context, queued: Boolean = false, musicPreload: Boolean = false,
        store: androidx.media3.datasource.cache.Cache = mediaCache(context)): androidx.media3.datasource.cache.CacheDataSource.Factory {
        val http = androidx.media3.datasource.DefaultHttpDataSource.Factory()
            .setUserAgent(com.metrolist.music.utils.YTPlayerUtils.PLAYBACK_USER_AGENT)
            .setAllowCrossProtocolRedirects(true)
        // Bound stalls, not total download time. A healthy slow transfer keeps its turn.
        if (queued) http.setConnectTimeoutMs(5_000).setReadTimeoutMs(5_000)
        val transport = if (queued) http else {
            val probe = androidx.media3.datasource.DefaultHttpDataSource.Factory()
                .setUserAgent(com.metrolist.music.utils.YTPlayerUtils.PLAYBACK_USER_AGENT)
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(2_000).setReadTimeoutMs(2_000)
            androidx.media3.datasource.DataSource.Factory {
                com.music.spotui.audio.MusicHttpSource(http, probe, safeDuration = { key ->
                    val reserve = musicReserve
                    if (reserve != null && reserve.key == key &&
                        reserve.safeUntil >= SystemClock.elapsedRealtime()) reserve.duration else 0L
                }) {
                    musicPreload || !com.music.spotui.data.preferences.PodcastResumeStore.isEpisode(currentRequest)
                }
            }
        }
        val upstream = androidx.media3.datasource.DefaultDataSource.Factory(context, transport)
        return androidx.media3.datasource.cache.CacheDataSource.Factory()
            .setCache(store)
            .apply {
                // Commit progressive queue prefixes while the same HTTP read continues.
                // A skip need not race a multi-megabyte open cache span.
                if (musicPreload) setCacheWriteDataSinkFactory(
                    androidx.media3.datasource.cache.CacheDataSink.Factory()
                        .setCache(store).setFragmentSize(512L * 1024)
                )
            }
            .setUpstreamDataSourceFactory(upstream)
            .setFlags(androidx.media3.datasource.cache.CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            .setCacheKeyFactory(com.music.spotui.audio.LosslessCacheKeyFactory)
    }

    internal fun storyMusicFactory(context: Context, store: androidx.media3.datasource.cache.Cache): androidx.media3.datasource.DataSource.Factory {
        // Read existing player spans first. Preview-only writes stay in the small story cache.
        val stories = playbackSourceFactory(context, musicPreload = true, store = store)
        return androidx.media3.datasource.cache.CacheDataSource.Factory()
            .setCache(mediaCache(context))
            .setCacheWriteDataSinkFactory(null)
            .setCacheKeyFactory(com.music.spotui.audio.LosslessCacheKeyFactory)
            .setFlags(androidx.media3.datasource.cache.CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            .setUpstreamDataSourceFactory(stories)
    }

    private fun playbackSourceFactory(context: Context, musicPreload: Boolean = false,
        store: androidx.media3.datasource.cache.Cache = mediaCache(context)): androidx.media3.datasource.DataSource.Factory {
        val cacheFactory = cacheDataSourceFactory(context, musicPreload = musicPreload, store = store)

        val resolvingFactory = androidx.media3.datasource.ResolvingDataSource.Factory(cacheFactory) { dataSpec ->
            if (!dataSpec.key.isNullOrBlank()) {
                return@Factory dataSpec
            }
            val uriStr = dataSpec.uri.toString()
            val cleanId = trackIdRegistry.entries.firstOrNull { (_, spotifyId) ->
                spotifyId.isNotBlank() && uriStr.contains(spotifyId)
            }?.value

            val stableKey = com.music.spotui.audio.LosslessCacheKeyFactory.buildCacheKey(cleanId, uriStr)
            dataSpec.buildUpon()
                .setKey(stableKey)
                .build()
        }

        return com.music.spotui.audio.ResilientPlaybackDataSourceFactory(resolvingFactory)
    }

    private fun createResilientDataSourceFactory(context: Context): androidx.media3.datasource.DataSource.Factory {
        val resilientFactory = playbackSourceFactory(context)

        return com.music.spotui.audio.LiveFlacBitrateDataSourceFactory(
            upstreamFactory = resilientFactory,
            isEnabled = { currentSource.startsWith("Lossless") },
            mediaIdResolver = { dataSpec ->
                dataSpec.key ?: dataSpec.uri.toString()
            },
            isParserCandidate = { dataSpec, mediaId ->
                dataSpec.uri.toString().contains(".flac", ignoreCase = true) ||
                        currentSource.startsWith("Lossless")
            },
            sampleRateProvider = { null },
            onBitrate = { mediaId, bitrate, _, _ ->
                if (currentSource.startsWith("Lossless")) {
                    val kbps = bitrate / 1000
                    val baseQuality = currentQuality.substringBefore(" •")
                    val newQuality = if (baseQuality.isNotBlank()) "$baseQuality • $kbps kbps" else "$kbps kbps"
                    currentQuality = newQuality
                }
            }
        )
    }

    private val queueWriters = java.util.concurrent.ConcurrentHashMap.newKeySet<() -> Unit>()
    private val activeQueueWrites = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun uriIsYoutubeAudio(url: String) =
        android.net.Uri.parse(url).host?.endsWith(".googlevideo.com") == true

    private suspend fun cacheQueuedTrack(url: String, appContext: Context, song: String, emptyReads: EmptyPreloadReads, selectedInput: PreparedMatchInput?, report: (String) -> Unit): PreloadWrite {
        if (!url.startsWith("http")) {
            val bytes=runCatching {java.io.File(android.net.Uri.parse(url).path.orEmpty()).length()}.getOrDefault(0)
            preloadStates.update { it + (song to PreloadStatus(bytes, bytes, "Downloaded", bytes)) }
            return PreloadWrite.DONE
        }
        if (!com.music.spotui.data.preferences.isPreloadEnabled(appContext)) return PreloadWrite.DONE
        return try {
            val query = song.ifBlank { currentRequest }
            val stableKey = playbackCacheKey(query, url)
            val music = uriIsYoutubeAudio(url) && !com.music.spotui.data.preferences.PodcastResumeStore.isEpisode(query)
            val bitrate=Regex("(\\d+) kbps").find(qualityCache[query].orEmpty())?.groupValues?.get(1)?.toIntOrNull()?.times(1000) ?: 160_000
            val cache = mediaCache(appContext)
            val uri = android.net.Uri.parse(url)
            fun length() = musicLength(cache, stableKey, uri).takeIf { it > 0 } ?: resolvedLengths[query] ?: 0L
            val target = com.music.spotui.audio.QueuePreloadPolicy.targetBytes(length(), durationRegistry[query] ?: 0, bitrate)
            // Let the playback transport negotiate the range and length for music.
            val spec = androidx.media3.datasource.DataSpec.Builder()
                .setUri(uri)
                .setKey(stableKey)
                .apply { if (!music) setLength(target) }
                .setFlags(androidx.media3.datasource.DataSpec.FLAG_ALLOW_CACHE_FRAGMENTATION)
                .build()
            var publishedAt=0L
            fun publish(bytes: Long, state: String, goal: Long = target) {
                val length = length()
                val visibleBytes = if (state == "Loading" && length > 0) bytes.coerceAtMost(length - 1) else bytes
                val status = PreloadStatus(visibleBytes, goal, state, length, stableKey)
                preloadStates.update { it + (query to status) }
            }
            val reader = if (music) com.music.spotui.audio.QueueAudioRead() else null
            val legacy = if (music) null else cacheDataSourceFactory(appContext, queued = true).setFlags(
                androidx.media3.datasource.cache.CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR or
                    androidx.media3.datasource.cache.CacheDataSource.FLAG_BLOCK_ON_CACHE).createDataSource()
            val writer = legacy?.let { ds -> androidx.media3.datasource.cache.CacheWriter(ds, spec, null) {_,written,_->
                val now=android.os.SystemClock.elapsedRealtime()
                if(now-publishedAt>500){publishedAt=now
                    if (boundState?.isBuffering?.value == true)
                        throw java.io.InterruptedIOException("Yield to playback")
                    // CacheWriter includes the open span before SimpleCache commits it.
                    publish(maxOf(written, cache.getCachedBytes(stableKey, 0, target)), "Loading")
                }
            } }
            val cancel: () -> Unit = { reader?.cancel(); writer?.cancel() }
            if (!writingKeys.add(stableKey)) {
                report("otra escritura activa")
                return PreloadWrite.RETRY
            }
            temporaryAudio.register(song, stableKey)
            pruneTemporaryAudio()
            queueWriters.add(cancel)
            activeQueueWrites.add(query)
            try {
                if (clearingPlaybackCache) return PreloadWrite.DONE
                val goal = kotlinx.coroutines.runInterruptible(Dispatchers.IO) {
                    if (reader == null) {
                        checkNotNull(writer).cache()
                        com.music.spotui.audio.QueuePreloadPolicy.targetBytes(length(), durationRegistry[query] ?: 0, bitrate)
                    } else {
                        val source = playbackSourceFactory(appContext, musicPreload = true).createDataSource()
                        try {
                            val opened = source.open(spec)
                            val size = opened.takeIf { it > 0 } ?: length()
                            reader.drain(size, { buffer, count -> source.read(buffer, 0, count) }) { received ->
                                val now = SystemClock.elapsedRealtime()
                                if (now - publishedAt >= 500) {
                                    publishedAt = now
                                    publish(received, "Loading", size.takeIf { it > 0 } ?: target)
                                }
                            }
                        } finally {
                            source.close()
                        }
                    }
                }
                val bytes = cache.getCachedBytes(stableKey, 0, goal)
                val complete = cache.isCached(stableKey, 0, goal)
                currentCoroutineContext().ensureActive()
                if (complete && music && selectedInput != null && selectedInput == queueInput(song, appContext) &&
                    goal > 0 && goal == length() && goal < com.music.spotui.audio.QueuePreloadPolicy.MAX_TRACK_BYTES) {
                    queuedAudio.put(song, QueueAudio(selectedInput, url, stableKey, goal,
                        sourceCache[song] ?: "YouTube", qualityCache[song].orEmpty(),
                        StreamSelections.get(appContext, song)?.videoId))
                }
                publish(bytes, if (complete) "Ready" else "Partial", goal)
                if (complete) PreloadWrite.DONE else PreloadWrite.RETRY
            } finally {
                cancel()
                queueWriters.remove(cancel)
                activeQueueWrites.remove(query)
                runCatching { legacy?.close() }
                writingKeys.remove(stableKey)
                pruneTemporaryAudio()
                if (query in prefetchTargets && preloadStates.value[query]?.state == "Loading") {
                    publish(cache.getCachedBytes(stableKey, 0, target), "Partial")
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            val query = song
            val old=preloadStates.value[query] ?: PreloadStatus()
            if (query in prefetchTargets) preloadStates.update { states ->
                states + (query to old.copy(state = if (old.bytes > 0) "Partial" else "Failed"))
            }
            Log.d(TAG, "Audio preload incomplete", failure)
            val http = generateSequence<Throwable>(failure) { it.cause }
                .filterIsInstance<androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException>()
                .firstOrNull()?.responseCode
            report(when {
                http != null -> "descarga HTTP " + http
                failure is java.net.SocketTimeoutException -> "tiempo de descarga agotado"
                failure is java.io.InterruptedIOException -> "descarga interrumpida"
                else -> "descarga · " + failure.javaClass.simpleName
            })
            val stalled = http == null && !com.music.spotui.data.preferences.PodcastResumeStore.isEpisode(song) &&
                emptyReads.shouldRenew(url, old.bytes, failure, isNetworkAvailable(appContext))
            if ((stalled || http in listOf(401, 403, 404, 410)) && song in prefetchTargets &&
                song != currentRequest && rejectSignedAudio(song, url, appContext)) {
                PreloadWrite.RENEW
            } else PreloadWrite.RETRY
        }
    }

    @Volatile private var startupTapAtMs = 0L
    private var measuredStartupGeneration = -1L
    private val skipWindow = MusicSkipWindow()
    private val queueSearchRounds = QueueSearchRounds<SongItem>()
    private val podcastPlayback = PodcastPlayback<YTPlayerUtils.PlaybackData>(
        scope, ttlSeconds = { it.streamExpiresInSeconds.toLong() }
    )

    private suspend fun episodeAudio(query: String, context: Context,
        quality: com.metrolist.music.constants.AudioQuality, active: Boolean
    ): YTPlayerUtils.PlaybackData? = podcastPlayback.resolve(query, quality.name, active) { id ->
        YTPlayerUtils.playerResponseForPlayback(
            videoId = id, audioQuality = quality,
            connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager,
            skipValidation = true,
        ).getOrNull()
    }

    private suspend fun resolveEpisode(query: String, context: Context, foreground: Boolean, preview: Boolean): String? {
        if (foreground && currentRequest == query) {
            boundState?.updateResolveError(null)
            updateResolveStatus(true, "Cargando audio del episodio original...")
        }
        val quality = com.music.spotui.data.preferences.currentStreamingQuality(context)
        val data = episodeAudio(query, context, quality.audioQuality, foreground || preview) ?: run {
            if (foreground && currentRequest == query)
                boundState?.updateResolveError("No se pudo cargar el audio de este episodio.")
            return null
        }
        data.format.contentLength?.let { resolvedLengths[query] = it }
        rememberYouTubeGain(context, query, data.streamUrl,
            data.audioConfig?.loudnessDb ?: data.format.loudnessDb, data.audioConfig?.perceptualLoudnessDb)
        if (foreground && currentRequest == query) {
            currentSource = "YouTube podcast"
            currentQuality = (data.format.bitrate / 1000).toString() + " kbps"
            boundState?.updateResolveDetailNote(currentSource + " · " + currentQuality)
            updateResolveStatus(false)
        }
        return data.streamUrl
    }

    private val storySelections = StorySelections()
    private val streamResolutions = com.music.spotui.util.SharedWork<String, String?>(scope)

    // Only retire the rejected CDN signature. Never reset a choice, override, or Drive link.
    private val renewing = com.music.spotui.util.ExpiringLruCache<String, String>(16, 90_000L)
    internal fun rejectSignedAudio(song: String, url: String, context: Context): Boolean {
        if (!uriIsYoutubeAudio(url)) return false
        if (song.startsWith("yt_ep:")) {
            podcastPlayback.invalidate(song) { it.streamUrl == url }
            YTPlayerUtils.rejectPlaybackUrl(url, PodcastPlayback.videoId(song))
            return true
        }
        if (queuedAudio.get(song)?.url == url) queuedAudio.remove(song)
        val videoId = if (song.startsWith("yt_local:")) song.removePrefix("yt_local:")
            else StreamSelections.get(context, song)?.videoId
        val firstRejection = YTPlayerUtils.rejectPlaybackUrl(url, videoId)
        if (firstRejection && song == currentRequest) YouTube.renewPlayerTransport()
        if (streamCache.remove(song, url) || !streamCache.containsKey(song)) {
            if (!videoId.isNullOrBlank()) renewing.put(song, videoId)
            preparedPlayback.remove(song)
            streamValidatedAt.remove(song)
            streamExpiresAt.remove(song)
        }
        if (com.music.spotui.data.preferences.getCachedStream(context, song)?.first == url)
            com.music.spotui.data.preferences.clearCachedStream(context, song)
        return true
    }

    private fun isNextMusic(song: String) = song == prefetchTargets.firstOrNull() &&
        !com.music.spotui.data.preferences.PodcastResumeStore.isEpisode(song)

    internal suspend fun resolveStreamUrl(song: String, appContext: Context, forPlayback: Boolean = false, preview: Boolean = false, queueLookup: Boolean = false, speculative: Boolean = false): String? {
        while (clearingPlaybackCache) delay(25L)
        (if (sharedManualLink(song, appContext)) null else com.music.spotui.data.preferences.downloadedPathForQuery(appContext, song,
            spotifyTrackId = trackIdRegistry[song].orEmpty()))?.let { path ->
            if (forPlayback) {
                currentSource = "Downloaded"
                currentQuality = java.io.File(path).extension.uppercase()
                boundState?.updateResolveDetailNote("Source: Downloaded Local File • Format: $currentQuality")
                updateResolveStatus(false)
            }
            return android.net.Uri.fromFile(java.io.File(path)).toString()
        }
        if (song.startsWith("sync_pending:")) {
            if (forPlayback) { boundState?.updateResolveError("Este archivo se está sincronizando. Espera a que termine la descarga."); updateResolveStatus(false) }
            return null
        }
        if (song.startsWith("content://") || song.startsWith("file://")) {
            if (forPlayback) {
                currentSource = "Local file"
                currentQuality = song.substringBefore('?').substringAfterLast('.', "").uppercase().takeIf { it.length in 2..5 }.orEmpty()
            }
            return song
        }
        if (song.startsWith("yt_ep:")) return resolveEpisode(song, appContext, forPlayback, preview)
        if (song.startsWith("episode:")) return null // Handled by the Spotify episode player.
        val fresh = !com.music.spotui.data.preferences.useSongLinks(appContext) &&
            !song.startsWith("yt_local:") && videoIdFromYouTubeLink(song) == null
        if (forPlayback || preview) {
            cachedQueueAudio(song, appContext)?.let { ready ->
                if (!forPlayback) return ready.url
                queueSearchRounds.remove(song)
                currentSource = ready.source
                currentQuality = ready.quality
                boundState?.updateResolveDetailNote("Audio completo de la cola · " + ready.quality)
                boundState?.updateResolveError(null)
                updateResolveStatus(false)
                return ready.url
            }
        }
        // "Search each time" means once per play, not once per HTTP retry.
        // Never consult Drive or persistent candidate caches in this mode.
        val freshRound: SearchRound<SongItem>? = when {
            !fresh -> null
            forPlayback -> queueSearchRounds.take(song)
            queueLookup -> queueSearchRounds.preload(song)
            else -> java.util.concurrent.ConcurrentHashMap()
        }
        val workKey = storySelections.workKey(song, fresh, preview)
        val startedAtMs = android.os.SystemClock.elapsedRealtime()
        suspend fun resolve(): String? = withResolutionPreparation(
            prepare = { ensureSpotifyMatchMetadata(song, appContext) },
            // The matcher starts its leading query in parallel with metadata.
            // Drive, direct links and cached candidates need no speculative search.
        ) { metadata ->
            var attempt = 0
            var previousCost = 0L
            // The queue pipeline already retries pending music with backoff.
            val maxAttempts = if (forPlayback || preview || (!speculative && isNextMusic(song))) 3 else 1
            while (attempt < maxAttempts) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val retry = attempt > 0
                if (retry) acquireWakeLock(appContext, "spotui:retry_resolve", 15_000L)
                val value = try {
                    if (retry) delay(musicRetryDelay(attempt, previousCost))
                    val start = android.os.SystemClock.elapsedRealtime()
                    try {
                        // Preserve one independent final search if every candidate failed.
                        val lastChance = fresh && (forPlayback || preview) && attempt == maxAttempts - 1
                        doResolveStreamUrl(song, appContext, forPlayback, metadata, fresh = fresh, preview = preview,
                            freshRound = if (lastChance) null else freshRound)
                    } finally {
                        previousCost = android.os.SystemClock.elapsedRealtime() - start
                        Log.i("SpotidroidStartup", "audio attempt=" + (attempt + 1) + " cost=" + previousCost +
                            "ms playback=" + forPlayback + " preview=" + preview)
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Log.w(TAG, "Stream resolution attempt failed", failure)
                    null
                } finally { if (retry) releaseWakeLock("spotui:retry_resolve") }
                if (value != null) return@withResolutionPreparation value
                if (searchRecovery.remainingMs() > 0 ||
                    (!forPlayback && !preview && searchRecovery.deferPreload()))
                    return@withResolutionPreparation null
                attempt++
            }
            null
        }
        try {
            suspend fun lookup(): String? {
                val shared = streamResolutions.result(workKey) { resolve() }
                // A foreground request may inherit a one-attempt speculative miss.
                return shared.value ?: if ((forPlayback || preview || (!speculative && isNextMusic(song))) && shared.reused && searchRecovery.remainingMs() == 0L)
                    streamResolutions.await(workKey) { resolve() } else null
            }
            val value = if (preview) {
                searchRecovery.recover(active = { true }, lookup = ::lookup)
            } else if (!forPlayback) {
                lookup()
            } else searchRecovery.recover(
                active = { currentRequest == song && playWhenResolved },
                keepRetrying = true,
                wait = { ms ->
                    boundState?.updateResolveError(null)
                    updateResolveStatus(true, searchRecovery.lastResponse + " · Reintento en " + (ms + 999) / 1000 + " s…")
                    var left = ms
                    while (left > 0L && currentRequest == song && playWhenResolved) {
                        val slice = minOf(left, 1_000L)
                        delay(slice)
                        left -= slice
                    }
                }
            ) {
                val generation = playbackGeneration.get()
                fun stillRequested() = generation == playbackGeneration.get() &&
                    currentRequest == song && playWhenResolved
                awaitMusicResolution(
                    retryIfActive = { stillRequested() && searchRecovery.remainingMs() == 0L },
                    recover = {
                        // A preload may have finished during the failed attempt. Recheck
                        // the current edit, quality, selected video and every cached byte.
                        val phase = boundState?.resolveStatus?.value.orEmpty()
                        recordAudioIncident("Recuperando audio tras agotar el plazo · " + phase, failure = true)
                        updateResolveStatus(true, "Recuperando audio…")
                        cachedQueueAudio(song, appContext)?.let { ready ->
                            currentSource = ready.source
                            currentQuality = ready.quality
                            ready.url
                        }
                    },
                    onInterrupted = {
                        recordAudioIncident("Búsqueda compartida interrumpida · reintentando")
                        if (currentRequest == song) updateResolveStatus(true, "Reintentando búsqueda…")
                    },
                    onTimeout = {
                        if (stillRequested() && searchRecovery.remainingMs() == 0L) {
                            val phase = boundState?.resolveStatus?.value.orEmpty()
                            recordAudioIncident("Tiempo agotado al resolver audio · " + phase, failure = true)
                            updateResolveStatus(false)
                            boundState?.updateResolveError("La búsqueda ha tardado demasiado. Pulsa reproducir para reintentar.")
                        }
                    },
                    lookup = ::lookup,
                )
            }
            if (value == null && forPlayback && currentRequest == song &&
                playWhenResolved && searchRecovery.remainingMs() > 0) {
                boundState?.updateResolveError(searchRecovery.lastResponse)
            }
            if (value != null && forPlayback && currentRequest == song) {
                sourceCache[song]?.let { source ->
                    currentSource = source
                    currentQuality = qualityCache[song].orEmpty()
                    boundState?.updateResolveDetailNote("Source: $source • Format: $currentQuality")
                }
                updateResolveStatus(false)
            }
            return value
        } finally {
            Log.i("SpotidroidStartup", "resolution total=${android.os.SystemClock.elapsedRealtime() - startedAtMs}ms cached=${streamCache.containsKey(song)}")
        }
    }

    private val visibleStories = java.util.concurrent.ConcurrentHashMap<String, Int>()

    private suspend fun storyStream(key: String, context: Context, active: Boolean): String? {
        if (!active) return resolveStreamUrl(key, context, preview = true)
        visibleStories.compute(key) { _, count -> (count ?: 0) + 1 }
        searchBroker.playbackChanged()
        return try {
            resolveStreamUrl(key, context, preview = true)
        } finally {
            visibleStories.computeIfPresent(key) { _, count -> if (count > 1) count - 1 else null }
            searchBroker.playbackChanged()
        }
    }

    internal suspend fun resolveCollectionStory(song: com.music.spotui.data.entity.SongsModel, context: Context,
        rejectedUrl: String? = null, activePreview: Boolean = true): String? {
        val url = song.url
        if (com.music.spotui.data.preferences.PodcastResumeStore.isEpisode(url)) {
            if (rejectedUrl != null) rejectSignedAudio(url, rejectedUrl, context)
            return resolveStreamUrl(url, context, preview = activePreview)
        }
        // A preview failure only invalidates that transport URL. Never take the
        // main player's last selected ID as the identity of a different preview.
        if (rejectedUrl != null && uriIsYoutubeAudio(rejectedUrl)) {
            YTPlayerUtils.rejectPlaybackUrl(rejectedUrl, storySelections.videoForRejectedUrl(rejectedUrl))
        }
        val interactive = activePreview
        val alternative =
            com.music.spotui.data.preferences.getAlternativeStream(
                context, com.music.spotui.data.preferences.alternativeStreamKey(song),
            )
        if (alternative?.isLocal == true) return alternative.value
        if (alternative?.isYouTube == true) {
            val key = "yt_local:" + alternative.value
            return storyStream(key, context, interactive)
        }
        registerTracksForResolution(listOf(song), context)
        return storyStream(url, context, interactive)
    }

    internal fun pauseForCollectionStories(): () -> Unit {
        val generation = playbackGeneration.get()
        val resume = com.music.spotui.sync.CloudPlayback.remotePlaying() == null && isResolvingOrPlaying()
        if (resume) pause()
        return {
            if (resume && playbackGeneration.get() == generation &&
                com.music.spotui.sync.CloudPlayback.remotePlaying() == null && !isResolvingOrPlaying()) play()
        }
    }

    internal fun playFromCollectionStory(
        context: Context, songs: List<com.music.spotui.data.entity.SongsModel>,
        song: com.music.spotui.data.entity.SongsModel, source: String,
    ) {
        val state = boundState ?: return
        state.updateQueue(songs, startSongId = song.id, sourceName = source)
        val index = state.queue.value.indexOfFirst { it.id == song.id && it.url == song.url }.coerceAtLeast(0)
        state.updateSongState(song.coverUri, song.title, song.singer, true, song.id, index, song.album)
        com.music.spotui.ui.notification.PodcastCover.preserve(context, song)
        playSong(song.url, context, "song/${song.id}")
    }

    private suspend fun doResolveStreamUrl(song: String, appContext: Context, forPlayback: Boolean,
        metadataLookup: suspend () -> TrackMatchMetadata?, failedManualVideo: String? = null, fresh: Boolean = false, preview: Boolean = false,
        freshRound: SearchRound<SongItem>? = null): String? {

        val quality = com.music.spotui.data.preferences.currentStreamingQuality(appContext)
        if (song.startsWith("yt_local:")) {
            val originalVideo = song.removePrefix("yt_local:")
            if (!originalVideo.matches(Regex("[A-Za-z0-9_-]{11}"))) return null
            val shared = driveLink(song)
            val videoId = shared?.videoId ?: originalVideo
            val selected = resolveYtPlayback("https://www.youtube.com/watch?v=$videoId", quality.audioQuality, appContext, forPlayback, preview = preview)
            val playback = if (selected == null && videoId != originalVideo) {
                if (!preview && isNetworkAvailable(appContext)) forgetDriveLink(song, driveLinkKey(song), shared)
                resolveYtPlayback("https://www.youtube.com/watch?v=$originalVideo", quality.audioQuality, appContext, forPlayback, preview = preview)
            } else selected
            playback ?: return null
            if (preview) return playback.streamUrl
            StreamSelections.resolved(appContext, song, if (selected == null) originalVideo else videoId)
            rememberYouTubeGain(appContext, song, playback.streamUrl,
                playback.audioConfig?.loudnessDb ?: playback.format.loudnessDb,
                playback.audioConfig?.perceptualLoudnessDb)
            if (forPlayback) {
                currentSource = "YouTube (local playlist)"
                currentQuality = "${playback.format.bitrate / 1000} kbps"
            }
            return playback.streamUrl
        }
        val savedLink = driveLink(song)?.takeUnless { it.videoId == failedManualVideo || (fresh && !it.manual) }
        val matcherVersion = "audio-v9-recording-duration"
        fun matchTier() = "${quality.name}:$matcherVersion:${explicitRegistry[song] ?: "unknown"}" +
            matchCacheVersion(song) + (savedLink?.videoId?.let { "|drive:$it" } ?: "")
        var expectedTier = matchTier()

        val meta = metadataRegistry[song]
        val matchSong = boundState?.queue?.value?.firstOrNull { it.url == song }
        val songArtist = meta?.artist?.ifBlank { null } ?: matchSong?.singer?.ifBlank { null } ?: if (forPlayback) metaArtist else ""
        val rawTitle = meta?.title?.ifBlank { null } ?: matchSong?.title?.ifBlank { null } ?: cleanTrackTitle(song, songArtist)
        val cleanTitle = cleanTrackTitle(rawTitle, songArtist)
        val songAlbum = meta?.album ?: matchSong?.album
        val songDurationMs = durationRegistry[song]?.toLong() ?: matchSong?.durationMs?.takeIf { it > 0 }?.toLong()
        val flacSpotifyId = trackIdRegistry[song] ?: matchSong?.spotifyTrackId?.ifBlank { null } ?: spotifyTrackIdForPlayback(song)

        if (forPlayback) {
            resolutionLogs.clear()
            logResolution("Resolving stream for '$cleanTitle' by '$songArtist'")
            boundState?.updateResolveError(null)
            updateResolveStatus(true, "Checking alternative source...")
        }
        val originalAlternative = localAlternativeStreamForPlayback(song, appContext)
            ?.takeUnless { it.isYouTube && (it.value == failedManualVideo || it.value == failedDriveOverrides[song]) }
        val sharedOverride = savedLink?.takeIf { it.manual && originalAlternative?.isLocal != true }
        val alternative = sharedOverride?.videoId?.let {
            com.music.spotui.data.preferences.AlternativeStream(
                com.music.spotui.data.preferences.AlternativeStream.TYPE_YOUTUBE, it, "Google Drive",
            )
        } ?: originalAlternative
        alternative?.let { alt ->
            return when {
                alt.isLocal -> {
                    if (alt.value.startsWith("sync_pending:")) {
                        if (forPlayback) {
                            boundState?.updateResolveError("Este archivo se está sincronizando. Espera a que termine la descarga.")
                            updateResolveStatus(false)
                        }
                        return null
                    }
                    if (forPlayback) {
                        currentSource = "Alternative file"
                        currentQuality = alt.label.substringAfterLast('.', "").uppercase().takeIf { it.length in 2..5 }.orEmpty()
                        val note = "Source: Alternative File • Format: ${currentQuality.ifBlank { "Local" }}"
                        logResolution("✓ Playing user alternative local file")
                        boundState?.updateResolveDetailNote(note)
                        updateResolveStatus(false)
                    }
                    if (!preview) StreamSelections.local(appContext,song)
                    alt.value
                }
                alt.isYouTube -> {
                    if (sourceCache[song] == "Alternative YouTube" && qualityTierCache[song] == expectedTier &&
                        (streamExpiresAt[song] ?: 0L) > System.currentTimeMillis() + 30_000L &&
                        StreamSelections.get(appContext, song)?.videoId == alt.value) {
                        streamCache[song]?.takeUnless(YTPlayerUtils::wasRejected)?.let { cached ->
                            if (forPlayback) {
                                currentSource = "Alternative YouTube"
                                currentQuality = qualityCache[song].orEmpty()
                                boundState?.updateResolveDetailNote("Source: $currentSource • Format: $currentQuality (Loaded from memory cache)")
                                updateResolveStatus(false)
                            }
                            return cached
                        }
                    }
                    if (forPlayback) {
                        currentSource = "Alternative YouTube"
                        currentQuality = ""
                        logResolution("Resolving user alternative YouTube link...")
                    }
                    val playback = resolveYtPlayback("https://www.youtube.com/watch?v=${alt.value}", quality.audioQuality, appContext, forPlayback = forPlayback, preview = preview) ?: run {
                        if (!preview && sharedOverride != null && renewing.get(song) != alt.value && isNetworkAvailable(appContext)) {
                            failedDriveOverrides[song] = alt.value
                            forgetDriveLink(song, driveLinkKey(song), sharedOverride)
                            return doResolveStreamUrl(song, appContext, forPlayback, metadataLookup,
                                failedManualVideo = alt.value, fresh = fresh, preview = preview, freshRound = freshRound)
                        }
                        if (forPlayback) updateResolveStatus(false)
                        return null
                    }
                    if (preview) return playback.streamUrl
                    StreamSelections.resolved(appContext,song,alt.value,"Manual")
                    playback.format.contentLength?.let {resolvedLengths[song]=it}
                    val codec = playback.format.mimeType
                        .substringAfter("codecs=\"", "").substringBefore('"').substringBefore('.')
                        .uppercase()
                    val ytQuality = listOf(codec, "${playback.format.bitrate / 1000} kbps")
                        .filter { it.isNotBlank() }.joinToString(" ")
                    if (forPlayback) {
                        currentQuality = ytQuality
                        val note = "Source: Alternative YouTube • Format: $ytQuality"
                        logResolution("✓ Alternative YouTube stream resolved ($ytQuality)")
                        boundState?.updateResolveDetailNote(note)
                        updateResolveStatus(false)
                    }

                    streamCache[song] = playback.streamUrl
                    streamExpiresAt[song] = System.currentTimeMillis() +
                        ((playback.streamExpiresInSeconds.toLong() - 90L).coerceIn(60L, 21_600L) * 1000L)
                    qualityTierCache[song] = expectedTier
                    streamValidatedAt[song] = System.currentTimeMillis()
                    sourceCache[song] = if (forPlayback) currentSource else "Alternative YouTube"
                    qualityCache[song] = if (forPlayback) currentQuality else ytQuality

                    val altLoudness = playback.audioConfig?.loudnessDb ?: playback.format.loudnessDb
                    rememberYouTubeGain(appContext, song, playback.streamUrl, altLoudness, playback.audioConfig?.perceptualLoudnessDb)
                    if (altLoudness != null) loudnessCache[song] = altLoudness else loudnessCache.remove(song)

                    playback.streamUrl
                }
                else -> {
                    if (forPlayback) updateResolveStatus(false)
                    null
                }
            }
        }

        if (forPlayback) {
            updateResolveStatus(true)
        }
        val networkAvailable = isNetworkAvailable(appContext)
        // A previously selected recording needs no new Spotify round trip just
        // because its metadata verification TTL elapsed. Edits, quality/content
        // changes, invalidation or an expiring URL all reject this fast path.
        flacSpotifyId?.let { id -> com.music.spotui.data.api.ExplicitContentStore.known(appContext, id)?.let { rating ->
            if (explicitRegistry[song] != true && explicitRegistry[song] != rating) {
                explicitRegistry[song] = rating
                withContext(Dispatchers.Main) { boundState?.updateContentRating(song, rating) }
            }
        } }
        expectedTier = matchTier()
        if (!fresh) {
            preparedPlayback.get(song, preparedMatchInput(song, expectedTier), System.currentTimeMillis())?.let { url ->
                if (!YTPlayerUtils.wasRejected(url) && streamCache[song] == url && sourceCache[song] == "YouTube") {
                    if (forPlayback) {
                        currentSource = "YouTube"
                        currentQuality = qualityCache[song].orEmpty()
                        boundState?.updateResolveDetailNote("Source: YouTube • Format: $currentQuality (Prepared queue audio)")
                        updateResolveStatus(false)
                    }
                    return url
                }
            }
            // Older stored SongsModel records defaulted every GQL track to false.
            // Verify those snapshots before reusing either URL or candidate caches.
            val diskStreamBeforeVerification = com.music.spotui.data.preferences.getCachedStream(appContext, song)
            if (networkAvailable && flacSpotifyId != null &&
                (streamCache.containsKey(song) || diskStreamBeforeVerification != null)) {
                if (!hasRecentVerifiedMetadata(song)) metadataLookup()
                else ensureMatchingContentRating(song, flacSpotifyId, appContext)
                expectedTier = matchTier()
            }
            // On a miss, the matcher can start its searches while it verifies the metadata.
            // A fast cache hit is useful only when the CDN signature is still valid.
            // Without this guard, the player could try a stale URL, hit 403 and spend
            // much longer recovering than a fresh resolution would take.
            val expiration = streamExpiresAt[song]
            if (!preview && expiration != null && expiration <= System.currentTimeMillis() + 30_000L) {
                streamCache.remove(song)
                streamExpiresAt.remove(song)
                streamValidatedAt.remove(song)
                sourceCache.remove(song)
                qualityCache.remove(song)
                qualityTierCache.remove(song)
            }
            suspend fun canOpenCached(url: String): Boolean {
                if (YTPlayerUtils.wasRejected(url)) return false
                if (forPlayback || preview || isNextMusic(song) || !networkAvailable) return true
                val key = com.music.spotui.audio.LosslessCacheKeyFactory.buildCacheKey(flacSpotifyId, url)
                return runCatching {
                    mediaCache(appContext).getCachedBytes(key, 0, 100_000L) > 0
                }.getOrDefault(false) || streamStillValid(song, url)
            }
            if (!preview) streamCache[song]?.let { url ->
                if (qualityTierCache[song] == expectedTier && sourceCache[song] == "YouTube") {
                    if (canOpenCached(url)) {
                        if (forPlayback) {
                            currentSource = sourceCache[song] ?: "YouTube"
                            currentQuality = qualityCache[song] ?: ""
                            val src = currentSource
                            val q = currentQuality
                            val note = if (q.isNotBlank()) "Source: $src • Format: $q (Loaded from memory cache)" else "Source: $src (Loaded from memory cache)"
                            logResolution("✓ Stream served directly from session memory cache ($src, $q)")
                            boundState?.updateResolveDetailNote(note)
                            updateResolveStatus(false)
                        }
                        return url
                    } else {
                        streamCache.remove(song)
                        sourceCache.remove(song)
                        qualityCache.remove(song)
                        qualityTierCache.remove(song)
                    }
                } else {
                    streamCache.remove(song)
                    sourceCache.remove(song)
                    qualityCache.remove(song)
                    qualityTierCache.remove(song)
                }
            }
            if (forPlayback) {
                updateResolveStatus(true)
            }
            diskStreamBeforeVerification?.let {
                com.music.spotui.data.preferences.getCachedStream(appContext, song,
                    expectedTier = if (networkAvailable || song in editedMatchQueries) expectedTier else null)
            }?.let { (url, source, cachedQuality) ->
                if (canOpenCached(url)) {
                    if (preview) return url
                    streamCache[song] = url
                    sourceCache[song] = source
                    qualityCache[song] = cachedQuality
                    qualityTierCache[song] = expectedTier
                    if (forPlayback) {
                        currentSource = source
                        currentQuality = cachedQuality
                        val note = if (cachedQuality.isNotBlank()) "Source: $source • Format: $cachedQuality (Loaded from disk cache)" else "Source: $source (Loaded from disk cache)"
                        logResolution("✓ Stream served from persistent disk cache ($source, $cachedQuality)")
                        boundState?.updateResolveDetailNote(note)
                        updateResolveStatus(false)
                    }
                    return url
                } else if (!preview) {
                    com.music.spotui.data.preferences.clearCachedStream(appContext, song)
                }
            }
        }
        if (forPlayback) {
            updateResolveStatus(true, "Locating local file...")
        }
        com.music.spotui.data.preferences.downloadedPathForQuery(appContext, song)?.let { path ->
            if (forPlayback) {
                currentSource = "Downloaded"
                currentQuality = path.substringAfterLast('.', "").uppercase()
                val note = "Source: Downloaded Local File • Format: $currentQuality"
                logResolution("✓ Playing downloaded offline file ($currentQuality)")
                boundState?.updateResolveDetailNote(note)
                updateResolveStatus(false)
            }
            return android.net.Uri.fromFile(java.io.File(path)).toString()
        }

        if (forPlayback) {
            currentSource = "YouTube"
            currentQuality = ""
            updateResolveStatus(true, "Locating YouTube source...")
            logResolution("Resolving audio via YouTube Music.")
        }

        val playback = resolveYtPlayback(song, quality.audioQuality, appContext, forPlayback = forPlayback,
            metadataLookup = metadataLookup, savedLink = savedLink?.takeUnless { it.manual }, fresh = fresh, preview = preview, searchRound = freshRound)
        if (playback == null) {
            if (forPlayback) {
                val cacheKey = videoCandidateCacheKey(song,YouTube.SearchFilter.FILTER_SONG)
                val cachedCandidates = videoCandidatesCache[cacheKey]
                val reason = when {
                    searchRecovery.remainingMs() > 0 -> searchRecovery.lastResponse
                    cachedCandidates == null -> "YouTube search failed"
                    cachedCandidates.isEmpty() -> "No matching song found on YouTube"
                    else -> lastYtFailureReason ?: "All candidates failed to resolve"
                }
                if (searchRecovery.remainingMs() == 0L) {
                    boundState?.updateResolveError(reason)
                    updateResolveStatus(false)
                }
            }
            return null
        }
        if (preview) return playback.streamUrl
        expectedTier = matchTier()
        val codec = playback.format.mimeType
            .substringAfter("codecs=\"", "").substringBefore('"').substringBefore('.')
            .uppercase()
        val ytQuality = listOf(codec, "${playback.format.bitrate / 1000} kbps")
            .filter { it.isNotBlank() }.joinToString(" ")
        if (forPlayback) {
            currentSource = "YouTube"
            currentQuality = ytQuality
            val note = "Source: YouTube • Format: $ytQuality"
            boundState?.updateResolveDetailNote(note)
            updateResolveStatus(false)
        }
        if (fresh) {
            rememberYouTubeGain(appContext, song, playback.streamUrl,
                playback.audioConfig?.loudnessDb ?: playback.format.loudnessDb, playback.audioConfig?.perceptualLoudnessDb)
            return playback.streamUrl
        }
        streamCache[song] = playback.streamUrl
        streamValidatedAt[song] = System.currentTimeMillis()
        streamExpiresAt[song] = System.currentTimeMillis() +
            ((playback.streamExpiresInSeconds.toLong() - 90L).coerceIn(60L, 21_600L) * 1000L)
        sourceCache[song] = "YouTube"
        qualityCache[song] = ytQuality
        qualityTierCache[song] = expectedTier
        preparedPlayback.put(song, preparedMatchInput(song, expectedTier), playback.streamUrl,
            streamExpiresAt[song] ?: 0L)
        val ytLoudness = playback.audioConfig?.loudnessDb ?: playback.format.loudnessDb
        rememberYouTubeGain(appContext, song, playback.streamUrl, ytLoudness, playback.audioConfig?.perceptualLoudnessDb)
        if (ytLoudness != null) loudnessCache[song] = ytLoudness else loudnessCache.remove(song)
        com.music.spotui.data.preferences.setCachedStream(
            appContext, song, playback.streamUrl, "YouTube", ytQuality,
            playback.streamExpiresInSeconds, qualityTier = expectedTier,
        )
        return playback.streamUrl
    }

    private fun sharedManualLink(song: String, context: Context): Boolean =
        !com.music.spotui.data.preferences.PodcastResumeStore.isEpisode(song) &&
            isNetworkAvailable(context) && driveLink(song)?.manual == true &&
            localAlternativeStreamForPlayback(song, context)?.isLocal != true

    private fun alternativeStreamForPlayback(
        song: String,
        context: Context,
    ): com.music.spotui.data.preferences.AlternativeStream? {
        val local = localAlternativeStreamForPlayback(song, context)
        if (local?.isLocal == true) return local
        val manual = driveLink(song)?.takeIf { it.manual }?.videoId
        return manual?.let { com.music.spotui.data.preferences.AlternativeStream(
            com.music.spotui.data.preferences.AlternativeStream.TYPE_YOUTUBE, it, "Google Drive",
        ) } ?: local?.takeUnless { it.isYouTube && it.value == failedDriveOverrides[song] }
    }

    private fun localAlternativeStreamForPlayback(
        song: String,
        appContext: Context,
    ): com.music.spotui.data.preferences.AlternativeStream? {
        val key = alternativeKeyRegistry[song]
            ?: boundState?.queue?.value?.firstOrNull { it.url == song }?.let {
                com.music.spotui.data.preferences.alternativeStreamKey(it)
            }
            ?: spotifyTrackIdForPlayback(song)?.let {
                com.music.spotui.data.preferences.alternativeStreamKeyForSpotifyId(it)
            }
        return key?.let { com.music.spotui.data.preferences.getAlternativeStream(appContext, it) }
    }

    private val downloading = java.util.Collections.newSetFromMap(
        java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    )
    @Volatile var onDownloadsChanged: (() -> Unit)? = null

    private val downloadProgress = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val downloadingSongs =
        java.util.concurrent.ConcurrentHashMap<String, com.music.spotui.data.entity.SongsModel>()

    enum class DownloadStage { QUEUED, DOWNLOADING, LYRICS, PAUSED }
    private val downloadLyricsSlots=Semaphore(2)
    fun completeDownloadedLyrics(context:Context) {
        scope.launch {com.music.spotui.data.preferences.getDownloadedSongs(context).forEach {song->
            try {cacheDownloadedLyrics(song)}catch(cancelled:CancellationException){throw cancelled}
            catch(error:Exception){Log.w(TAG,"Could not cache lyrics for ${song.title}",error)}
        }}
    }
    private suspend fun cacheDownloadedLyrics(song:com.music.spotui.data.entity.SongsModel) {
        if(com.music.spotui.data.preferences.PodcastResumeStore.isEpisode(song.url))return
        downloadLyricsSlots.withPermit {
            withTimeoutOrNull(20_000) {
                LyricsApi.fetch(song.title,song.singer,song.album,song.durationMs/1000,song.spotifyTrackId,retryMiss=true)
            }
        }
    }
    data class DownloadQueueEntry(
        val song: com.music.spotui.data.entity.SongsModel,
        val progress: Int,
        val stage: DownloadStage,
    )

    private val downloadLock = Any()
    private val queuedDownloads = LinkedHashMap<String, DownloadQueueEntry>()
    private val downloadJobs = HashMap<String, Job>()
    private val activeDownloadConnections = java.util.concurrent.ConcurrentHashMap<String, java.net.HttpURLConnection>()
    private val _downloadQueue = MutableStateFlow<List<DownloadQueueEntry>>(emptyList())
    /** Includes both active transfers and songs waiting for the two download slots. */
    val downloadQueue = _downloadQueue.asStateFlow()

    private val downloadGate = DownloadTransferGate(2)
    val pausedDownloads = downloadGate.paused
    private val downloadBatches = HashMap<Set<String>, Job>()
    private val downloadStartupChecks = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private var downloadPublication: Job? = null
    private fun recording(song: com.music.spotui.data.entity.SongsModel) =
        com.music.spotui.data.preferences.downloadRecordingKey(song.url, song.spotifyTrackId)

    private fun publishDownloads() = synchronized(downloadLock) {
        if (downloadPublication?.isActive != true) {
            downloadPublication = scope.launch {
                delay(250)
                synchronized(downloadLock) { _downloadQueue.value = queuedDownloads.values.toList(); downloadPublication = null }
            }
        }
    }

    fun pauseDownloads(songs: List<com.music.spotui.data.entity.SongsModel>, pause: Boolean) {
        val keys = songs.map(::recording).toSet()
        synchronized(downloadLock) {
            downloadGate.pause(keys, pause)
            queuedDownloads.replaceAll { _, entry ->
                if (recording(entry.song) in keys) entry.copy(stage = if (pause) DownloadStage.PAUSED else DownloadStage.QUEUED) else entry
            }
            _downloadQueue.value = queuedDownloads.values.toList()
        }
    }

    private suspend fun awaitDownloadSlot(query: String) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - (downloadStartupChecks[query] ?: 0L) >= 250L) {
            awaitAudioStartup()
            downloadStartupChecks[query] = now
        }
        val key = downloadingSongs[query]?.let(::recording) ?: query
        downloadGate.await(query, key)
        updateDownloadEntry(query) { if (it.stage == DownloadStage.QUEUED || it.stage == DownloadStage.PAUSED) it.copy(stage = DownloadStage.DOWNLOADING) else it }
    }

    fun manageCollectionDownloads(songs: List<com.music.spotui.data.entity.SongsModel>, context: Context, delete: Boolean) {
        val keys = songs.map(::recording).toSet()
        scope.launch {
            val batches = synchronized(downloadLock) { downloadBatches.filterKeys { it == keys }.values.toList() }
            batches.forEach { it.cancel() }; batches.forEach { it.join() }
            val tasks = synchronized(downloadLock) { queuedDownloads.filterValues { recording(it.song) in keys }.keys.mapNotNull { q ->
                activeDownloadConnections[q]?.disconnect()
                downloadJobs[q]?.also { it.cancel() }
            } }
            tasks.forEach { it.join() }
            pauseDownloads(songs, false)
            if (delete) {
                com.music.spotui.data.preferences.getDownloadedEntries(context).filter { recording(it.first) in keys }.forEach {
                    com.music.spotui.data.preferences.removeDownload(context, it.first.id.toString(), notify = false)
                }
                com.music.spotui.data.preferences.notifyDownloadsChanged()
                com.music.spotui.util.BackupHelper.scheduleAutoBackup(context)
            }
        }
    }

    private fun updateDownloadEntry(query: String, transform: (DownloadQueueEntry) -> DownloadQueueEntry) {
        synchronized(downloadLock) {
            val existing = queuedDownloads[query] ?: return
            val next = transform(existing)
            if (next != existing) {
                queuedDownloads[query] = next
                publishDownloads()
            }
        }
    }

    fun isDownloading(query: String): Boolean = downloading.contains(query)

    fun downloadProgress(query: String): Int = downloadProgress[query] ?: -1

    fun downloadingSnapshot(): List<Pair<com.music.spotui.data.entity.SongsModel, Int>> =
        downloadQueue.value.map { it.song to it.progress }

    /** Cancels an active transfer or removes a waiting track without affecting others. */
    fun cancelDownload(query: String) {
        val job = synchronized(downloadLock) { downloadJobs[query] }
        job?.cancel(CancellationException("Download cancelled by user"))
        // Disconnect the HTTP stream so a blocked read can finish promptly.
        activeDownloadConnections[query]?.disconnect()
    }

    @Volatile var lastDownloadError: String? = null

    private fun openDownloadConn(url: String): java.net.HttpURLConnection =
        (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
            connectTimeout = 15000
            readTimeout = 30000
            instanceFollowRedirects = true
            setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14; Pixel) AppleWebKit/537.36 " +
                        "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36",
            )
        }

    private suspend fun httpDownloadRanged(url: String, tmpFile: java.io.File, query: String): Boolean {
        val chunk = 8L * 1024 * 1024 // 8 MB
        var total = -1L
        var position = 0L
        downloadProgress[query] = 0
        try {
            java.io.BufferedOutputStream(tmpFile.outputStream()).use { output ->
                outer@ while (true) {
                    awaitDownloadSlot(query)
                    val end = if (total > 0) minOf(position + chunk - 1, total - 1) else position + chunk - 1
                    var attempt = 0
                    var fullBody = false
                    while (true) {
                        awaitDownloadSlot(query)
                        attempt++
                        val conn = openDownloadConn(url)
                        activeDownloadConnections[query] = conn
                        conn.setRequestProperty("Range", "bytes=$position-$end")
                        try {
                            val code = conn.responseCode
                            if (code !in 200..299) {
                                lastDownloadError = "Stream returned HTTP $code"
                                return false
                            }
                            if (total < 0) {
                                total = conn.getHeaderField("Content-Range")
                                    ?.substringAfter('/')?.toLongOrNull()
                                    ?: conn.contentLengthLong
                            }
                            fullBody = code == 200
                            conn.inputStream.use { input ->
                                val buf = ByteArray(64 * 1024)
                                // A server may ignore Range after reconnecting an idle paused stream.
                                // Consume the already saved prefix rather than appending it twice.
                                var skip = if (code == 200) position else 0L
                                while (skip > 0) {
                                    awaitDownloadSlot(query)
                                    val read = input.read(buf, 0, minOf(skip, buf.size.toLong()).toInt())
                                    if (read < 0) { lastDownloadError = "Incomplete stream on resume"; return false }
                                    skip -= read
                                }
                                while (true) {
                                    awaitDownloadSlot(query)
                                    val r = input.read(buf)
                                    currentCoroutineContext().ensureActive()
                                    if (r < 0) break
                                    output.write(buf, 0, r)
                                    position += r
                                    if (total > 0) {
                                        val pct = ((position * 100) / total).toInt().coerceIn(0, 100)
                                        if (downloadProgress[query] != pct) {
                                            downloadProgress[query] = pct
                                            updateDownloadEntry(query) { it.copy(progress = pct) }
                                        }
                                    }
                                }
                            }
                            break
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            currentCoroutineContext().ensureActive()
                            Log.w(TAG, "chunk @${position} failed (attempt $attempt): ${e.message}")
                            if (attempt >= 4) {
                                lastDownloadError = e.message ?: "Connection reset"
                                return false
                            }
                        } finally {
                            activeDownloadConnections.remove(query, conn)
                            conn.disconnect()
                        }
                    }
                    if (fullBody) { total = position; break@outer }
                    if (total in 1..position) break@outer
                    if (total < 0) break@outer
                }
            }
            awaitDownloadSlot(query)
            downloadProgress[query] = 100
            updateDownloadEntry(query) { it.copy(progress = 100) }
            return total <= 0 || position >= total
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            lastDownloadError = e.message ?: "Download error"
            return false
        }
    }


    fun downloadAll(songs: List<com.music.spotui.data.entity.SongsModel>, context: Context) {
        val appContext = context.applicationContext
        val keys = songs.map(::recording).toSet()
        synchronized(downloadLock) {
            if (downloadBatches[keys]?.isActive == true) return
            val batch = scope.launch(start = CoroutineStart.LAZY) {
                try { songs.forEach { currentCoroutineContext().ensureActive(); enqueueDownload(it, appContext) } }
                finally { synchronized(downloadLock) { downloadBatches.remove(keys) } }
            }
            downloadBatches[keys] = batch
            batch.start()
        }
    }

    private fun enqueueDownload(
        song: com.music.spotui.data.entity.SongsModel,
        appContext: Context,
        onComplete: (Boolean) -> Unit = {},
    ) {
        val query = song.url
        if (query.isBlank()) {
            mainHandler.post { onComplete(false) }
            return
        }
        if (com.music.spotui.data.preferences.isDownloaded(appContext, song.id.toString())) {
            scope.launch {runCatching {cacheDownloadedLyrics(song)};withContext(Dispatchers.Main){onComplete(true)}}
            return
        }
        synchronized(downloadLock) {
            if (!downloading.add(query)) return // Already queued or downloading
            downloadingSongs[query] = song
            downloadProgress[query] = 0
            queuedDownloads[query] = DownloadQueueEntry(song, 0, DownloadStage.QUEUED)
            publishDownloads()

            val job = scope.launch(start = CoroutineStart.LAZY) {
                var ok = false
                var cancelled = false
                try {
                    awaitDownloadSlot(query)
                    ok = downloadSongSuspend(song, appContext)
                } catch (e: CancellationException) {
                    cancelled = true
                    Log.d(TAG, "Download cancelled: ${song.title}")
                } catch (e: Exception) {
                    lastDownloadError = e.message ?: "Unexpected download error"
                    Log.e(TAG, "Download failed: ${song.title}", e)
                } finally {
                    downloadGate.release(query)
                    downloadStartupChecks.remove(query)
                    activeDownloadConnections.remove(query)?.disconnect()
                    downloading.remove(query)
                    downloadingSongs.remove(query)
                    downloadProgress.remove(query)
                    synchronized(downloadLock) {
                        downloadJobs.remove(query)
                        queuedDownloads.remove(query)
                        publishDownloads()
                    }
                    onDownloadsChanged?.invoke()
                    withContext(NonCancellable + Dispatchers.Main) {
                        if (!ok && !cancelled) {
                            android.widget.Toast.makeText(
                                appContext,
                                "Download failed: ${lastDownloadError ?: "unknown reason"}",
                                android.widget.Toast.LENGTH_LONG,
                            ).show()
                        }
                        onComplete(ok)
                    }
                }
            }
            downloadJobs[query] = job
            job.start()
        }
    }

    fun allDownloaded(
        songs: List<com.music.spotui.data.entity.SongsModel>,
        context: Context,
    ): Boolean {
        if (songs.isEmpty()) return false
        val appContext = context.applicationContext
        return songs.all {
            com.music.spotui.data.preferences.isDownloaded(appContext, it.id.toString())
        }
    }

    private suspend fun downloadSongSuspend(
        song: com.music.spotui.data.entity.SongsModel,
        appContext: Context,
    ): Boolean {
        lastDownloadError = null
        var ok = false
        var attempt = 0
        try {
            while (attempt < 3 && !ok) {
                currentCoroutineContext().ensureActive()
                attempt++
                try {
                    ok = downloadToFile(song, appContext)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastDownloadError = e.message ?: "Unexpected error"
                }
                if (!ok && attempt < 3) delay(1000L)
            }
            if (ok && !com.music.spotui.data.preferences.PodcastResumeStore.isEpisode(song.url)) {
                updateDownloadEntry(song.url){it.copy(stage=DownloadStage.LYRICS)}
                try {cacheDownloadedLyrics(song)} catch(cancelled:CancellationException){throw cancelled}
                catch(error:Exception){Log.w(TAG,"Audio saved; lyrics unavailable for ${song.title}",error)}
            }
            return ok
        } finally {
            // A failed or cancelled transfer must not leave a partial download.
            if (!ok) {
                val dir = java.io.File(appContext.filesDir, "downloads")
                listOf("${song.id}.part", "${song.id}.flacpart", "${song.id}.mp3part")
                    .forEach { name -> runCatching { java.io.File(dir, name).delete() } }
            }
        }
    }

    fun downloadSong(
        song: com.music.spotui.data.entity.SongsModel,
        context: Context,
        onComplete: (Boolean) -> Unit = {},
    ) {
        scope.launch { enqueueDownload(song, context.applicationContext, onComplete) }
    }

    private suspend fun downloadToFile(
        song: com.music.spotui.data.entity.SongsModel,
        appContext: Context,
    ): Boolean {
        val dlQuality = com.music.spotui.data.preferences.getDownloadQuality(appContext)
        val losslessDownloading = losslessStreaming
        val query = song.url
        val episode = com.music.spotui.data.preferences.PodcastResumeStore.isEpisode(query)
        if (!episode) registerTracksForResolution(listOf(song))
        val alt = if (episode) null else alternativeStreamForPlayback(query,appContext)
        val chosenVideo = if (episode) null else com.music.spotui.audio.DownloadRecordingPolicy.videoId(alt,StreamSelections.get(appContext,query)?.videoId)

        if (!episode && alt == null && chosenVideo == null && (dlQuality.lossless || losslessDownloading)) {
            val flacOk = kotlinx.coroutines.withTimeoutOrNull(45_000) {
                runCatching { downloadLosslessTrackToFile(song, appContext) }.getOrDefault(false)
            } ?: false
            currentCoroutineContext().ensureActive()
            if (flacOk) return true
        }

        if (!youtubeEnabled && alt?.isLocal!=true) {
            lastDownloadError = "Track not available on configured audio providers"
            return false
        }


        val dir = java.io.File(appContext.filesDir, "downloads").apply { mkdirs() }
        val outFile = java.io.File(dir, "${song.id}.m4a")
        val tmpFile = java.io.File(dir, "${song.id}.part")

        if (alt != null && alt.isLocal) {
            val copyOk = runCatching {
                val uri = android.net.Uri.parse(alt.value)
                appContext.contentResolver.openInputStream(uri)?.use { input ->
                    java.io.FileOutputStream(tmpFile).use { output ->
                        input.copyTo(output)
                    }
                }
                true
            }.getOrDefault(false)

            if (!copyOk || !tmpFile.exists() || tmpFile.length() == 0L) {
                lastDownloadError = "Could not read alternative local file"
                runCatching { tmpFile.delete() }
                return false
            }

            currentCoroutineContext().ensureActive()
            if (!tmpFile.renameTo(outFile)) {
                lastDownloadError = "Couldn't save local alternative file"
                runCatching { tmpFile.delete() }
                return false
            }

            com.music.spotui.data.preferences.addDownload(appContext, song, outFile.absolutePath)
            downloadCoverImage(song.coverUri, java.io.File(dir, "${song.id}_cover.jpg"))
            return true
        }

        val targetQuery = if (episode) query else com.music.spotui.audio.DownloadRecordingPolicy.exactQuery(query,chosenVideo)
        val playback = (if (episode) episodeAudio(query, appContext, dlQuality.audioQuality, active = false)
            else resolveYtPlayback(targetQuery, dlQuality.audioQuality, appContext)) ?: run {
            lastDownloadError = "Couldn't resolve a stream"
            return false
        }

        if (!httpDownloadRanged(playback.streamUrl, tmpFile, song.url)) {
            if (episode) rejectSignedAudio(query, playback.streamUrl, appContext)
            runCatching { tmpFile.delete() }
            return false
        }
        currentCoroutineContext().ensureActive()
        if (!tmpFile.renameTo(outFile)) {
            lastDownloadError = "Couldn't save file"
            runCatching { tmpFile.delete() }
            return false
        }
        com.music.spotui.data.preferences.addDownload(appContext, song, outFile.absolutePath)
        if (!episode) {
            (chosenVideo ?: StreamSelections.get(appContext, targetQuery)?.videoId)?.let {
                StreamSelections.resolved(appContext, query, it, "Download")
            }
        }
        rememberYouTubeGain(
            appContext, song.url, android.net.Uri.fromFile(outFile).toString(),
            playback.audioConfig?.loudnessDb ?: playback.format.loudnessDb,
            playback.audioConfig?.perceptualLoudnessDb,
        )
        downloadCoverImage(song.coverUri, java.io.File(dir, "${song.id}_cover.jpg"))
        return true
    }

    private fun downloadCoverImage(coverUrl: String, destFile: java.io.File) {
        if (coverUrl.isBlank() || destFile.exists()) return
        runCatching {
            val conn = (java.net.URL(coverUrl).openConnection() as java.net.HttpURLConnection).apply {
                connectTimeout = 10000
                readTimeout = 10000
                instanceFollowRedirects = true
            }
            if (conn.responseCode in 200..299) {
                conn.inputStream.use { input ->
                    destFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
            }
        }
    }

    private suspend fun downloadLosslessTrackToFile(
        song: com.music.spotui.data.entity.SongsModel,
        appContext: Context,
    ): Boolean {
        val streamUrl = resolveStreamUrl(song.url, appContext, forPlayback = false)
        if (streamUrl.isNullOrBlank()) return false

        val source = sourceCache[song.url] ?: "Lossless"
        val quality = qualityCache[song.url] ?: "FLAC"

        if (source.contains("YouTube", ignoreCase = true) || streamUrl.contains("googlevideo.com") || streamUrl.contains("youtube.com")) {
            return false
        }

        val dir = java.io.File(appContext.filesDir, "downloads").apply { mkdirs() }
        val ext = when {
            streamUrl.contains(".flac", ignoreCase = true) || quality.contains("FLAC", ignoreCase = true) || source.contains("FLAC", ignoreCase = true) -> "flac"
            streamUrl.contains(".mp3", ignoreCase = true) || quality.contains("MP3", ignoreCase = true) || source.contains("MP3", ignoreCase = true) -> "mp3"
            else -> "flac"
        }
        val outFile = java.io.File(dir, "${song.id}.$ext")
        val tmpFile = java.io.File(dir, "${song.id}.${ext}part")

        val ok = if (streamUrl.contains("manifest") || streamUrl.contains(".mpd")) {
            com.metrolist.spotify.SpotiFlac.downloadDashFlacToFile(streamUrl, tmpFile)
        } else {
            httpDownloadRanged(streamUrl, tmpFile, song.url)
        }
        currentCoroutineContext().ensureActive()
        if (!ok) {
            Log.e(TAG, "Lossless download failed for ${song.title}: $lastDownloadError")
            runCatching { tmpFile.delete() }
            return false
        }
        currentCoroutineContext().ensureActive()
        if (!tmpFile.renameTo(outFile)) {
            runCatching { tmpFile.delete() }
            return false
        }
        com.music.spotui.data.preferences.addDownload(appContext, song, outFile.absolutePath)
        downloadCoverImage(song.coverUri, java.io.File(dir, "${song.id}_cover.jpg"))
        LyricsApi.removeFromCache(song.title, song.singer)
        val lyricsOk = runCatching {
            LyricsApi.fetch(song.title, song.singer, song.album, song.durationMs / 1000, song.spotifyTrackId)
        }.getOrNull() != null
        if (!lyricsOk) LyricsApi.removeFromCache(song.title, song.singer)
        Log.d(TAG, "Lossless downloaded ($source $quality): ${song.title}")
        return true
    }

    // ── Track-matching helpers ───────────────────────────────────────────────

    private val diacriticsRegex = Regex("""\p{Mn}+""")
    private val bracketRegex = Regex("""\([^)]*\)|\[[^\]]*\]""")
    private val featTailRegex = Regex("""\b(feat|ft|featuring)\b\.?.*""")
    private val nonAlnumRegex = Regex("""[^\p{L}\p{N}]""")
    private val dashSplitRegex = Regex("""\s+[-–—]\s+""")
    private val artistNoiseRegex = Regex("""(?i)\s*-\s*topic$|vevo$|\s+official$""")
    private val albumNoiseRegex = Regex(
        """(?i)\b(deluxe|expanded|anniversary|edition|remaster(ed)?|special|super|bonus|platinum|international|standard|explicit)\b"""
    )
    private val whitespaceRegex = Regex("""\s+""")
    private val coverArtistRegex = Regex(
        """\b(tribute|karaoke|covers?|orchestra|quartet|players|instrumental|lullab\w*|kids|nursery|ensemble|singers|studio band)\b"""
    )
    private val compilationRegex = Regex(
        """\b(greatest hits|best of|the best|hits|collection|essential|anthology|complete|number ones|now that|ultimate|very best|playlist|top \d+|bravo)\b"""
    )

    private val cleanTextCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun cleanTextForMatch(text: String): String {
        cleanTextCache[text]?.let { return it }
        val lower = Normalizer.normalize(text, Normalizer.Form.NFD).replace(diacriticsRegex, "").lowercase()
        val noBrackets = lower.replace(bracketRegex, " ")
        val noFeat = noBrackets.replace(featTailRegex, " ")
        val clean = noFeat.replace(nonAlnumRegex, "")
        val result = clean.ifEmpty { lower.replace(nonAlnumRegex, "") }
        if (cleanTextCache.size > 4096) cleanTextCache.clear()
        cleanTextCache[text] = result
        return result
    }

    private val artistMatchKeyCache = com.music.spotui.util.BoundedMemoizer<String, String>(1024)
    private fun artistKey(name: String): String =
        artistMatchKeyCache.getOrCompute(name) { cleanTextForMatch(name.trim().replace(artistNoiseRegex, "")) }

    private fun artistComparisonKey(name: String): String =
        artistKey(name).removePrefix("the").ifBlank { artistKey(name) }

    private fun sameArtist(a: String, b: String): Boolean =
        a.isNotBlank() && b.isNotBlank() &&
                (a == b || artistComparisonKey(a) == artistComparisonKey(b))

    private val albumMatchKeyCache = com.music.spotui.util.BoundedMemoizer<String, String>(512)
    private fun albumKey(name: String?): String = if (name == null) "" else
        albumMatchKeyCache.getOrCompute(name) { albumKeyUncached(name) }

    private fun albumKeyUncached(name: String?): String {
        if (name.isNullOrBlank()) return ""
        val head = name.split(dashSplitRegex, limit = 2)[0].replace(albumNoiseRegex, " ")
        return cleanTextForMatch(head)
    }

    private fun albumSearchText(name: String): String =
        name.replace(bracketRegex, " ")
            .split(dashSplitRegex, limit = 2)[0]
            .replace(albumNoiseRegex, " ")
            .replace(whitespaceRegex, " ")
            .trim()

    private class TitleParts(val baseKey: String, val decorations: String)

    private data class TitleMatchKey(val title: String, val artists: List<String>)
    private val titleMatchPartsCache = com.music.spotui.util.BoundedMemoizer<TitleMatchKey, TitleParts>(512)
    private fun parseTitle(title: String, artistKeys: Collection<String>): TitleParts =
        titleMatchPartsCache.getOrCompute(TitleMatchKey(title, artistKeys.toList())) {
            parseTitleUncached(title, artistKeys)
        }

    private fun parseTitleUncached(title: String, artistKeys: Collection<String>): TitleParts {
        var current = title
        val first = current.split(dashSplitRegex, limit = 2)
        if (first.size == 2 && artistKeys.any { sameArtist(cleanTextForMatch(first[0]), it) }) {
            current = first[1]
        }

        val decorations = StringBuilder()
        bracketRegex.findAll(current).forEach { decorations.append(' ').append(it.value) }
        val parts = current.replace(bracketRegex, " ").split(dashSplitRegex, limit = 2)
        if (parts.size == 2) decorations.append(' ').append(parts[1])

        val key = cleanTextForMatch(parts[0]).ifEmpty { cleanTextForMatch(title) }
        return TitleParts(key, decorations.toString())
    }

    private val versionPatterns: List<Pair<String, Regex>> = listOf(
        "remix" to Regex("""\b(remix(es|ed)?|rmx|rework(ed)?|bootleg|flip|mashup|refix|vip|club mix|dub mix|extended (mix|version)|megamix|dance mix|re-?edit)\b"""),
        "live" to Regex("""\b(live|en vivo|ao vivo|dal vivo|en directo|in concert|concert|unplugged)\b"""),
        "acoustic" to Regex("""\b(acoustic|acustico|acustica|unplugged|stripped|piano( version)?|orchestral|orchestra|symphonic|string quartet|strings|reimagined|re-imagined|sessions?|reprise)\b"""),
        "sped" to Regex("""\b(sped ?up|speed(ed)? ?up|nightcore|fast version|hyperspeed)\b"""),
        "slowed" to Regex("""\b(slowed( down)?|slow version|reverb|chopped|screwed|daycore)\b"""),
        "fx" to Regex("""\b(8d|16d|bass boost(ed)?|lo-?fi)\b"""),
        "instrumental" to Regex("""\b(instrumental|backing track|no vocals|without vocals|minus one|off vocal|karaoke|drumless)\b"""),
        "cover" to Regex("""\b(cover(ed)?|tribute|originally (performed )?by|made famous by|as made famous|in the style of|as performed by|performed by|sing ?along)\b"""),
        "acapella" to Regex("""\b(a ?cappella|acapella|vocals? only)\b"""),
        "demo" to Regex("""\b(demo|rough (mix|cut)|outtake|alternat(e|ive) (version|take|mix|recording)|alt\.? (version|take|mix)|early version|unreleased|rehearsal|work tape|take \d+|first version|home (recording|demo))\b"""),
        "edit" to Regex("""\b(radio edit|single edit|single version|radio version|radio mix|short version|edit version|album edit|tv edit|video edit|video version|edit)\b"""),
        "language" to Regex("""\b((spanish|espanol|portuguese|french|german|italian|japanese|korean|chinese|mandarin|hindi|arabic|russian|turkish|english) (version|ver)|version (en|in) \w+|en espanol|en ingles|in spanish|in english|latin version|spanglish( version)?)\b"""),
        "mono" to Regex("""\bmono\b"""),
    )
    private val albumRelevantFlags = setOf(
        "live", "cover", "acoustic", "remix", "instrumental", "sped", "slowed", "fx", "demo", "acapella",
    )

    // "X (in the style of Artist)", "Originally performed by Artist", "Karaoke ..." written WITHOUT
    // brackets live in the title itself, so decoration-based flags miss them (karaoke tracks used to win).
    private val coverCreditRegex = Regex("""\b(in the style of|originally performed by|originally by|made famous by|as made famous|as performed by|performed by|made popular by|tribute to)\b""")
    private val karaokeCreditRegex = Regex("""\b(karaoke|backing track|instrumental version)\b""")

    private val fullTitleMatchFlagsCache = com.music.spotui.util.BoundedMemoizer<String, Set<String>>(512)
    private fun fullTitleFlags(title: String): Set<String> =
        fullTitleMatchFlagsCache.getOrCompute(title) { fullTitleFlagsUncached(title) }

    private fun fullTitleFlagsUncached(title: String): Set<String> {
        if (title.isBlank()) return emptySet()
        val t = Normalizer.normalize(title.lowercase(), Normalizer.Form.NFD).replace(diacriticsRegex, "")
        val flags = HashSet<String>(2)
        if (coverCreditRegex.containsMatchIn(t)) flags += "cover"
        if (karaokeCreditRegex.containsMatchIn(t)) flags += "instrumental"
        return flags
    }

    private val versionFlagsCache = java.util.concurrent.ConcurrentHashMap<String, Set<String>>()

    private fun versionFlags(text: String): Set<String> {
        if (text.isBlank()) return emptySet()
        versionFlagsCache[text]?.let { return it }
        val t = Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD).replace(diacriticsRegex, "")
        val flags = versionPatterns.filter { it.second.containsMatchIn(t) }.map { it.first }.toSet()
        if (versionFlagsCache.size > 4096) versionFlagsCache.clear()
        versionFlagsCache[text] = flags
        return flags
    }

    private fun albumFlags(album: String?): Set<String> =
        if (album.isNullOrBlank()) emptySet() else versionFlags(album).intersect(albumRelevantFlags)

    private val remasterIdentityRegex = Regex(
        """\b(\d{4}\s*)?remaster(ed)?\b|\b(remaster(ed)?\s*(version|mix))\b""",
        RegexOption.IGNORE_CASE,
    )

    private val recordingMatchFlagsCache = com.music.spotui.util.BoundedMemoizer<String, Set<String>>(512)
    private fun recordingIdentityFlags(text: String): Set<String> =
        recordingMatchFlagsCache.getOrCompute(text) { recordingIdentityFlagsUncached(text) }

    private fun recordingIdentityFlagsUncached(text: String): Set<String> {
        if (text.isBlank()) return emptySet()
        val flags = versionFlags(text).toMutableSet()
        if (remasterIdentityRegex.containsMatchIn(text)) flags += "remaster"
        return flags
    }

    private val strongFlags = setOf("live", "cover", "remix", "instrumental", "sped", "slowed", "fx", "acapella")

    private fun isPlainSingleAlbum(album: String?, baseKey: String): Boolean =
        !album.isNullOrBlank() && albumKey(album) == baseKey &&
                !bracketRegex.containsMatchIn(album) && !dashSplitRegex.containsMatchIn(album)

    private val neutralDecorationRegex = Regex(
        """\b(remaster(ed)?|digitally|explicit|clean|official|audio|video|lyrics?|visualizer|hd|hq|version|album|original|deluxe|edition|feat|ft|featuring|with|\d{4})\b"""
    )

    private fun decorationKey(decor: String): String =
        Normalizer.normalize(decor.lowercase(), Normalizer.Form.NFD).replace(diacriticsRegex, "").replace(nonAlnumRegex, "")

    private fun hasUnknownDecoration(decor: String): Boolean {
        if (decor.isBlank()) return false
        val t = Normalizer.normalize(decor.lowercase(), Normalizer.Form.NFD).replace(diacriticsRegex, "")
        return t.replace(neutralDecorationRegex, " ").replace(nonAlnumRegex, "").isNotEmpty()
    }

    private val featMarkerRegex = Regex("""\b(feat|ft|featuring|with)\b""")
    private val officialMusicVideoRegex = Regex("""\bofficial music video\b""", RegexOption.IGNORE_CASE)
    private val officialUploadMarkerRegex = Regex(
        """\b(official\s+(audio|video)|official)\b""",
        RegexOption.IGNORE_CASE,
    )

    // Small preference for YouTube Music's official/label-style recordings over UGC uploads.
    // This is deliberately a bonus, not a hard filter, so the existing matcher still wins
    // whenever title/duration/version/album evidence is substantially better.
    private const val OFFICIAL_SOURCE_BONUS = 8
    private const val OFFICIAL_TITLE_BONUS = 2

    private class MatchCandidate(
        val item: SongItem, val stage: Int, val score: Int, val index: Int,
        val evidence: RecordingSelectionPolicy.Evidence, val officialVideo: Boolean,
    )

    private class VideoSearchPlan(
        val album: String?,
        val artist: String?,
        val title: String,
        val queries: List<String>,
        val videoQueries: List<String>,
    )

    /** If nothing at all matches, fall back to the first raw hit (old behaviour). Set false to fail instead. */
    private const val ALLOW_BLIND_LAST_RESORT = true

    private const val DURATION_PREFS = "spotui_duration_cache"
    private const val HTTP_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"

    private val approxDurationQueries: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    private class DurationRoute(val name: String, val approx: Boolean, val job: kotlinx.coroutines.Deferred<Int?>)

    private fun plausibleDurationMs(ms: Int): Boolean = ms in 1_000..10_800_000

    private fun cachedDurationMs(spotifyId: String?): Int? {
        if (spotifyId.isNullOrBlank()) return null
        val ctx = appCtx ?: return null
        return runCatching {
            ctx.getSharedPreferences(DURATION_PREFS, Context.MODE_PRIVATE).getInt(spotifyId, 0)
        }.getOrNull()?.takeIf { it > 0 }
    }

    private fun persistDurationMs(spotifyId: String?, ms: Int) {
        if (spotifyId.isNullOrBlank() || !plausibleDurationMs(ms)) return
        val ctx = appCtx ?: return
        runCatching {
            ctx.getSharedPreferences(DURATION_PREFS, Context.MODE_PRIVATE).edit().putInt(spotifyId, ms).apply()
        }
    }

    private fun httpGetText(url: String, timeoutMs: Int = 3000, headers: Map<String, String> = emptyMap()): String? {
        var conn: java.net.HttpURLConnection? = null
        return try {
            conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", HTTP_UA)
                setRequestProperty("Accept-Language", "en")
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
            }
            if (conn.responseCode !in 200..299) null
            else conn.inputStream.bufferedReader().use { it.readText() }
        } catch (e: Exception) {
            Log.w(TAG, "duration route: GET failed for $url (${e.javaClass.simpleName}: ${e.message})")
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun durationFromSpotifyEmbed(id: String): Int? {
        val html = httpGetText("https://open.spotify.com/embed/track/$id") ?: return null
        val m = Regex("\"duration\"\\s*:\\s*(\\d{4,8})").find(html) ?: return null
        return m.groupValues[1].toIntOrNull()?.takeIf { plausibleDurationMs(it) }
    }

    private fun durationFromSpotifyPage(id: String): Int? {
        val html = httpGetText("https://open.spotify.com/track/$id") ?: return null
        val a = Regex("<meta[^>]+property=[\"']music:duration[\"'][^>]*content=[\"'](\\d+)[\"']", RegexOption.IGNORE_CASE)
        val b = Regex("<meta[^>]+content=[\"'](\\d+)[\"'][^>]*property=[\"']music:duration[\"']", RegexOption.IGNORE_CASE)
        val sec = (a.find(html) ?: b.find(html))?.groupValues?.get(1)?.toIntOrNull() ?: return null
        return (sec * 1000).takeIf { plausibleDurationMs(it) }
    }

    private fun durationFromDeezerIsrc(isrc: String): Int? {
        val body = httpGetText("https://api.deezer.com/track/isrc:$isrc") ?: return null
        val json = org.json.JSONObject(body)
        if (json.has("error")) return null
        return (json.optInt("duration", 0) * 1000).takeIf { plausibleDurationMs(it) }
    }

    private fun durationFromMusicBrainz(isrc: String): Int? {
        val body = httpGetText(
            "https://musicbrainz.org/ws/2/recording?query=isrc:$isrc&fmt=json&limit=15",
            headers = mapOf("User-Agent" to "SpotUI/1.0 (android)", "Accept" to "application/json"),
        ) ?: return null
        val arr = org.json.JSONObject(body).optJSONArray("recordings") ?: return null
        val lengths = ArrayList<Int>()
        for (i in 0 until arr.length()) {
            val len = arr.optJSONObject(i)?.optInt("length", 0) ?: 0
            if (plausibleDurationMs(len)) lengths += len
        }
        if (lengths.isEmpty()) return null
        val bySecond = lengths.groupBy { it / 1000 }
        val bestCount = bySecond.values.maxOf { it.size }
        val top = bySecond.values.filter { it.size == bestCount }.map { it.sorted()[it.size / 2] }.sorted()
        return top[top.size / 2]
    }

    private fun durationFromDeezerSearch(title: String, artist: String, album: String?): Int? {
        val primaryArtist = artist.split(",", "&").first().trim()
        if (primaryArtist.isEmpty()) return null
        val q = "artist:\"$primaryArtist\" track:\"${cleanSpotifySearchTitle(title)}\""
        val body = httpGetText(
            "https://api.deezer.com/search?limit=15&q=" + java.net.URLEncoder.encode(q, "UTF-8")
        ) ?: return null
        val arr = org.json.JSONObject(body).optJSONArray("data") ?: return null
        val wantArtistKey = artistKey(primaryArtist)
        val artistKeys = listOf(wantArtistKey)
        val wantTitle = parseTitle(title, artistKeys)
        val wantFlags = recordingIdentityFlags(wantTitle.decorations)
        val wantAlbumKey = albumKey(album)
        val matches = ArrayList<Pair<Int, Boolean>>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val candArtist = o.optJSONObject("artist")?.optString("name").orEmpty()
            if (!sameArtist(artistKey(candArtist), wantArtistKey)) continue
            val candTitle = parseTitle(o.optString("title"), artistKeys)
            if (candTitle.baseKey != wantTitle.baseKey) continue
            if (recordingIdentityFlags(candTitle.decorations) != wantFlags) continue
            val ms = o.optInt("duration", 0) * 1000
            if (!plausibleDurationMs(ms)) continue
            val candAlbumKey = albumKey(o.optJSONObject("album")?.optString("title"))
            matches += ms to (wantAlbumKey.isNotEmpty() && candAlbumKey == wantAlbumKey)
        }
        matches.firstOrNull { it.second }?.let { return it.first }
        val ds = matches.map { it.first }
        val lo = ds.minOrNull() ?: return null
        val hi = ds.maxOrNull() ?: return null
        return if (hi - lo <= 2000) ds.first() else null
    }

    private suspend fun resolveDurationFallbacks(
        query: String,
        spotifyId: String?,
        isrcHint: String?,
        title: String?,
        artist: String?,
        album: String?,
    ): Int? {
        durationRegistry[query]?.takeIf { it > 0 }?.let { return it }

        boundState?.queue?.value?.firstOrNull { it.url == query }?.durationMs?.toLong()?.takeIf { it > 0 }
            ?.let { ms ->
                durationRegistry[query] = ms.toInt()
                Log.w(TAG, "duration for '$query': ${ms}ms via queue item")
                return ms.toInt()
            }

        cachedDurationMs(spotifyId)?.let { ms ->
            durationRegistry[query] = ms
            Log.w(TAG, "duration for '$query': ${ms}ms via persistent cache")
            return ms
        }

        val isrc = isrcHint?.takeIf { it.isNotBlank() } ?: spotifyId?.let { isrcRegistry[it] }
        fun route(name: String, approx: Boolean, block: () -> Int?) =
            DurationRoute(name, approx, scope.async(Dispatchers.IO) { runCatching { block() }.getOrNull() })

        val routes = ArrayList<DurationRoute>()
        if (!spotifyId.isNullOrBlank()) {
            routes += route("Spotify embed", false) { durationFromSpotifyEmbed(spotifyId) }
            routes += route("Spotify page", false) { durationFromSpotifyPage(spotifyId) }
        }
        if (!isrc.isNullOrBlank()) {
            routes += route("Deezer ISRC", false) { durationFromDeezerIsrc(isrc) }
            routes += route("MusicBrainz ISRC", true) { durationFromMusicBrainz(isrc) }
        }
        if (!title.isNullOrBlank() && !artist.isNullOrBlank()) {
            routes += route("Deezer search", true) { durationFromDeezerSearch(title, artist, album) }
        }
        if (routes.isEmpty()) {
            Log.w(TAG, "duration for '$query': no fallback route available")
            return null
        }

        val deadline = System.currentTimeMillis() + 6000L
        var found: Pair<DurationRoute, Int>? = null
        for (r in routes) {
            val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(1L)
            val ms = withTimeoutOrNull(remaining) { r.job.await() }
            Log.d(TAG, "duration route '${r.name}' -> ${ms ?: "none"}")
            if (ms != null && plausibleDurationMs(ms)) { found = r to ms; break }
        }
        routes.forEach { it.job.cancel() }

        val (chosen, ms) = found ?: run {
            Log.w(TAG, "duration for '$query': all fallback routes failed")
            return null
        }
        durationRegistry[query] = ms
        if (chosen.approx) approxDurationQueries.add(query) else approxDurationQueries.remove(query)
        if (!chosen.approx) persistDurationMs(spotifyId, ms)
        val durMsg = "duration for '$query': ${ms}ms via ${chosen.name}${if (chosen.approx) " (approximate)" else ""}"
        Log.w(TAG, durMsg)
        logResolution(durMsg)
        return ms
    }

    // Music selection remains unchanged. Concurrent FLAC and YouTube lookup
    // paths share an identical Spotify metadata request instead of racing the
    // same API (often hitting 429). Results still go through the original code.
    private val metadataWork = com.music.spotui.util.SharedWork<String, TrackMatchMetadata?>(scope)
    // Spotify metadata is authoritative after a successful exact track-ID read.
    // A remaster/live title still carries strong version flags and previously
    // triggered a new Spotify network request every time it was replayed.
    // Keep a short-lived proof keyed by ID and the exact immutable metadata.
    private val verifiedMatchMetadata = java.util.concurrent.ConcurrentHashMap<
        String, Triple<Long, String, TrackMatchMetadata>>()
    private const val VERIFIED_MATCH_TTL_MS = 10 * 60_000L
    private fun hasRecentVerifiedMetadata(query:String):Boolean = verifiedMatchMetadata[query]?.let {
        android.os.SystemClock.elapsedRealtime()-it.first in 0L until VERIFIED_MATCH_TTL_MS &&
            it.second==trackIdRegistry[query] && it.third==metadataRegistry[query]
    }==true
    /** Spotify already supplied this exact recording as a Track object.
     * Re-fetching it during the blue Searching stage makes music wait up to
     * 15 seconds for duplicate GQL calls (including unnecessary retries).
     * Only accept an UNMODIFIED, full-fidelity upstream snapshot; custom
     * metadata and uncertain/local tracks still use the original repair path.
     * None of the candidate matching/score/filters is changed. */
    fun registerVerifiedSpotifySnapshot(
        query: String, trackId: String, title: String,
        artist: String, album: String, durationMs: Int, explicit: Boolean,
    ) {
        if (query.isBlank() || trackId.length != 22 ||
            title.isBlank() || artist.isBlank() || album.isBlank() || durationMs <= 0) return
        val proof = TrackMatchMetadata(title, artist, album)
        metadataRegistry[query] = proof
        trackIdRegistry[query] = trackId
        durationRegistry[query] = durationMs
        explicitRegistry[query] = explicit
        onPlayerThread {boundState?.updateContentRating(query,explicit)}
        approxDurationQueries.remove(query)
        verifiedMatchMetadata[query] = Triple(
            android.os.SystemClock.elapsedRealtime(), trackId, proof)
        if (verifiedMatchMetadata.size > 250) {
            val now = android.os.SystemClock.elapsedRealtime()
            verifiedMatchMetadata.entries.removeIf {
                now - it.value.first !in 0L until VERIFIED_MATCH_TTL_MS
            }
        }
    }


    private suspend fun ensureSpotifyMatchMetadata(query: String, context: Context? = appCtx): TrackMatchMetadata? {
        return metadataWork.await(query) { ensureSpotifyMatchMetadataUnshared(query, context) }
    }

    private suspend fun ensureSpotifyMatchMetadataUnshared(query: String, context: Context?): TrackMatchMetadata? {
        val metadataStartedAt = android.os.SystemClock.elapsedRealtime()
        val currentMeta = metadataRegistry[query]
        val hasUsefulMeta = currentMeta?.let {
            it.title.isNotBlank() && it.artist.isNotBlank() && it.album.isNotBlank()
        } ?: false
        val spotifyId = trackIdRegistry[query] ?: spotifyTrackIdForPlayback(query)
        val verification = verifiedMatchMetadata[query]
        val verifiedRecent = currentMeta != null && spotifyId != null &&
            verification != null && verification.second == spotifyId &&
            verification.third == currentMeta &&
            android.os.SystemClock.elapsedRealtime() - verification.first in 0L until VERIFIED_MATCH_TTL_MS
        if (hasUsefulMeta && durationRegistry[query] != null &&
            explicitRegistry.containsKey(query) && verifiedRecent) {
            if (verifiedRecent) Log.d(TAG, "Spotify exact metadata reused for $spotifyId")
            return currentMeta
        }

        if (spotifyId == null) {
            resolveDurationFallbacks(query, null, null, currentMeta?.title, currentMeta?.artist, currentMeta?.album)
            return currentMeta
        }
        val track = coroutineScope {
            // Both exact-ID sources retain their original precedence, but their
            // network waits overlap. Never rank candidates until both finish.
            val rating = async { ensureMatchingContentRating(query, spotifyId, context) }
            val result = orderedFirstNotNull((0 until 3).toList(), parallelism = 2) { attempt, _ ->
                if (attempt > 0) delay(250L * attempt)
                try {
                    withTimeoutOrNull(5000L) { com.metrolist.spotify.Spotify.track(spotifyId).getOrNull() }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    Log.w(TAG, "Spotify metadata repair failed for $spotifyId (attempt ${attempt + 1})", failure)
                    null
                }
            }
            rating.await()
            result
        }
        Log.i("SpotidroidStartup", "spotifyMetadata lookup=${android.os.SystemClock.elapsedRealtime() - metadataStartedAt}ms success=${track != null}")
        if (track == null) {
            Log.w(TAG, "Spotify metadata unavailable for $spotifyId: trying duration fallbacks")
            resolveDurationFallbacks(query, spotifyId, null, currentMeta?.title, currentMeta?.artist, currentMeta?.album)
            return currentMeta
        }

        val repaired = TrackMatchMetadata(
            title = track.name,
            artist = track.artists.joinToString(", ") { it.name },
            album = track.album?.name ?: currentMeta?.album.orEmpty(),
        )
        metadataRegistry[query] = repaired
        trackIdRegistry[query] = spotifyId
        val repairedRating=context?.let {com.music.spotui.data.api.ExplicitContentStore.known(it,spotifyId)} ?: track.explicit
        explicitRegistry[query] = repairedRating
        withContext(Dispatchers.Main) {boundState?.updateContentRating(query,repairedRating)}
        if (verifiedMatchMetadata.size > 200) {
            val now = android.os.SystemClock.elapsedRealtime()
            verifiedMatchMetadata.entries.removeIf {
                now - it.value.first !in 0L until VERIFIED_MATCH_TTL_MS
            }
        }
        verifiedMatchMetadata[query] = Triple(
            android.os.SystemClock.elapsedRealtime(), spotifyId, repaired
        )
        if (track.durationMs > 0) {
            durationRegistry[query] = track.durationMs
            approxDurationQueries.remove(query)
            persistDurationMs(spotifyId, track.durationMs)
        }
        track.isrc?.takeIf { it.isNotBlank() }?.let { isrcRegistry[spotifyId] = it }
        if (durationRegistry[query] == null) {
            Log.w(TAG, "Spotify returned no duration for $spotifyId: trying duration fallbacks")
            resolveDurationFallbacks(query, spotifyId, track.isrc, track.name, repaired.artist, repaired.album)
        }
        return repaired
    }

    private suspend fun ensureMatchingContentRating(query: String, spotifyId: String, suppliedContext: Context?) {
        val context = suppliedContext ?: return
        if (!isNetworkAvailable(context)) return
        val known = com.music.spotui.data.api.ExplicitContentStore.known(context, spotifyId)
        val rating = when {
            explicitRegistry[query] == true -> true
            known != null -> known
            !hasRecentVerifiedMetadata(query) -> com.music.spotui.data.api.ExplicitContentStore.ensure(context, spotifyId)
            else -> null
        }
        if (rating != null) {
            explicitRegistry[query] = rating
            withContext(Dispatchers.Main) { boundState?.updateContentRating(query, rating) }
        }
    }

    // Reusing identical raw YouTube searches does not change the matcher:
    // every candidate, scoring rule, filter and order still see the SAME hits.
    // An in-flight search may be shared by multiple callers (e.g. album / queue),
    // avoiding duplicate network requests and rate-limit contention.
    private val searchBroker = MusicSearchBroker<SongItem>(scope)
    private val searchRecovery = MusicSearchRecovery()
    private val rawYtSearch = BoundedMusicSearch(concurrency = 2, timeoutMs = 6_000L)
    @Volatile private var lastSearchOutcome = "Sin consultas"

    internal suspend fun renewMusicSearch() {
        YouTube.renewMusicSearch(clearResults = true)
        searchBroker.clear()
        queueSearchRounds.clear()
        // The normal application warm-up can be waiting for this same playback
        // to start. Complete missing initialization without replacing an identity.
        if (YouTube.visitorData.isNullOrBlank()) {
            val visitor = withTimeoutOrNull(3500L) { YouTube.visitorData().getOrNull() }
            if (!visitor.isNullOrBlank() && YouTube.visitorData.isNullOrBlank()) YouTube.visitorData = visitor
        }
        lastSearchOutcome = "Conexión renovada manualmente"
    }

    private fun retireStalledSearch(observed: Long) {
        if (searchRecovery.remainingMs() > 0) return
        if (YouTube.retireSearch(observed))
            recordAudioIncident("Conexión de búsqueda renovada tras fallo de red")
    }

    private val variantCalls = java.util.concurrent.atomic.AtomicLong()
    private val searchCalls = java.util.concurrent.atomic.AtomicLong()

    internal suspend fun alternativeSearch(text: String): List<SongItem> {
        val hits = sharedYouTubeSearch(text, YouTube.SearchFilter.FILTER_SONG, true,
            java.util.concurrent.ConcurrentHashMap())
        if (hits.isEmpty() && searchRecovery.remainingMs() > 0) throw java.io.IOException(searchRecovery.lastResponse)
        return hits
    }

    private suspend fun sharedYouTubeSearch(
        q: String, filter: YouTube.SearchFilter, interactive: Boolean,
        round: MutableMap<SearchRequest, List<SongItem>>?,
        excluded: Set<String> = emptySet(),
        variant: Boolean = false,
        owner: String? = null,
        playing: () -> Boolean = { false },
    ): List<SongItem> {
        val epoch = synchronized(resolutionCacheLock) { resolutionCacheGeneration }
        val key = SearchRequest(q, filter.value, YouTube.searchSession, epoch)
        return searchBroker.search(key, interactive, round, exhausted = { hits ->
            excluded.isNotEmpty() && hits.all { it.id in excluded }
        }, playing = playing) {
            // Outside the transport timeout and after cache/flight checks. Skipping
            // again cancels this delay with the last waiter, before any HTTP call.
            if (owner != null && playing()) delay(skipWindow.remaining(owner))
            currentCoroutineContext().ensureActive()
            var sentOn: Long? = null
            rawYtSearch.run(onTimeout = { attempt ->
                lastSearchOutcome = if (sentOn == null) "Espera local agotada" else "Sin respuesta de red"
                sentOn?.let(::retireStalledSearch)
                sentOn = null
                recordAudioIncident("Tiempo de búsqueda agotado · intento " + attempt, failure = true)
            }) {
                val priority = interactive || playing()
                searchRecovery.search(priority, variant = variant, awaitPromotion = { ms ->
                    searchBroker.awaitPromotion(key, round != null, ms, playing)
                }) {
                    searchCalls.incrementAndGet()
                    if (variant) variantCalls.incrementAndGet()
                    val generation = YouTube.musicGeneration
                    sentOn = generation
                    val response = YouTube.search(q, filter, musicPlayback = true)
                    currentCoroutineContext().ensureActive()
                    sentOn = null
                    response.onSuccess { result ->
                        lastSearchOutcome = "Respuesta correcta · " + result.items.size + " resultados"
                    }.onFailure { failure ->
                            lastSearchOutcome = if (failure is YouTube.SearchRefused) "HTTP " + failure.status
                                else failure.javaClass.simpleName
                            if (failure is YouTube.SearchRefused) {
                                searchRecovery.refused(failure.status, failure.retryAfter, failure.html, failure.reason, background = !priority)
                                recordAudioIncident(searchRecovery.lastResponse +
                                    " · espera " + searchRecovery.remainingMs() / 1000 + " s", failure = true)
                            } else if (failure !is CancellationException) {
                                if (failure is java.net.SocketException || failure is java.net.SocketTimeoutException ||
                                    failure is java.io.EOFException) retireStalledSearch(generation)
                                recordAudioIncident("YouTube búsqueda · " + failure.javaClass.simpleName, failure = true)
                            }
                        }
                        .getOrNull()?.items?.filterIsInstance<SongItem>()
                }
            }
        }
    }

    private fun videoCandidateCacheKey(query:String,filter:YouTube.SearchFilter)=
        "$query|${filter.value}|MATCH_V18_CLASSIC_RESTORED:${explicitRegistry[query] ?: "unknown"}${matchCacheVersion(query)}"

    internal fun applyResolvedArtwork(query:String,url:String) {
        onPlayerThread {boundState?.updateResolvedArtwork(query,url)}
    }
    internal suspend fun artworkVideoId(song:com.music.spotui.data.entity.SongsModel,context:Context):String? {
        registerAlternativeKeys(listOf(song.url to com.music.spotui.data.preferences.alternativeStreamKey(song)))
        alternativeStreamForPlayback(song.url,context)?.let {return if(it.isYouTube)it.value else null}
        if(song.url.startsWith("yt_local:"))return song.url.removePrefix("yt_local:")
        videoIdFromYouTubeLink(song.url)?.let {return it}
        if(song.url.startsWith("content://") || song.url.startsWith("file://") || song.url.startsWith("/"))return null
        registerLossless(listOf(song.url to song.spotifyTrackId))
        registerDuration(listOf(song.url to song.durationMs))
        val rating=com.music.spotui.data.api.ExplicitContentStore.known(context,com.music.spotui.data.api.ratingSpotifyId(song)) ?: song.explicit
        registerExplicit(listOf(song.url to rating))
        registerMetadata(listOf(song.url to TrackMatchMetadata(song.title,song.singer,song.album)))
        // Resolve the actual playable result, including edition, source overrides,
        // quality, candidate failures and ordered fallback. Never use search.first().
        resolveStreamUrl(song.url,context,forPlayback=false) ?: return null
        return StreamSelections.get(context,song.url)?.videoId?.takeIf {it.isNotBlank()}
    }

    private suspend fun resolveVideoCandidates(
        query: String,
        filter: YouTube.SearchFilter = YouTube.SearchFilter.FILTER_SONG,
        forPlayback: Boolean = false,
        bypassCache:Boolean=false,
        fresh: Boolean = false,
        metadataLookup: (suspend () -> TrackMatchMetadata?)? = null,
        excludedVideos: Set<String> = emptySet(),
        warmAudio: ((String) -> Unit)? = null,
        requireTrustedAlternative: Boolean = false,
        maxEditionRank: Int = ContentEditionPolicy.UNKNOWN,
        previewSearch: Boolean = false,
        freshRound: MutableMap<SearchRequest, List<SongItem>>? = null,
    ): List<String> {
        val startingFailures = searchRecovery.failureCount
        val startedRestricted = searchRecovery.recovering || searchRecovery.deferPreload()
        val memo = if (fresh) freshRound ?: java.util.concurrent.ConcurrentHashMap() else null
        var cacheKey = videoCandidateCacheKey(query,filter)
        val epoch = synchronized(resolutionCacheLock) { resolutionCacheGeneration }
        val matchStartedAt = android.os.SystemClock.elapsedRealtime()
        if(!bypassCache && !fresh)videoCandidatesCache[cacheKey]?.let {
            Log.i("SpotidroidStartup", "ytCandidates memoryCache hits=${it.size}")
            return it
        }
        if(!bypassCache && !fresh)appCtx?.let { ctx ->
            com.music.spotui.data.preferences.getCachedVideoIds(ctx, cacheKey)?.let { cached ->
                synchronized(resolutionCacheLock) {
                    if (resolutionCacheGeneration == epoch) videoCandidatesCache[cacheKey] = cached
                }
                return cached
            }
        }
        if (forPlayback) {
            updateResolveStatus(true, "Comprobando datos de la canción…")
        }

        var wantExplicit = explicitRegistry[query]
        val baseSearchText = searchTextForPlayback(query)
        var searchText = if (wantExplicit == true) "$baseSearchText explicit" else baseSearchText

        if (searchText.length == 11 && !searchText.contains(' ')) return listOf(searchText)

        // Same targets / queries as before, derived from whatever metadata we have at this point.
        fun buildPlan(exactMeta: TrackMatchMetadata?): VideoSearchPlan {
            val registeredMeta = metadataRegistry[query]
            val queuedSong = boundState?.queue?.value?.firstOrNull { it.url == query }
            val album: String? = exactMeta?.album?.ifBlank { null }
                ?: registeredMeta?.album?.ifBlank { null }
                ?: queuedSong?.album?.ifBlank { null }
            val artist: String? = exactMeta?.artist?.ifBlank { null }
                ?: registeredMeta?.artist?.ifBlank { null }
                ?: queuedSong?.singer?.ifBlank { null }
                ?: if (forPlayback) metaArtist.ifBlank { null } else baseSearchText
            val title: String = exactMeta?.title?.ifBlank { null }
                ?: registeredMeta?.title?.ifBlank { null }
                ?: queuedSong?.title?.ifBlank { null }
                ?: cleanTrackTitle(query, artist ?: "")

            val artistForSearch = artist.orEmpty().trim()
            val titleForSearch = cleanSpotifySearchTitle(title).trim()
            val albumForSearch = album?.let { albumSearchText(it) }.orEmpty()
            val queries = linkedSetOf<String>().apply {
                add(searchText)
                if (titleForSearch.isNotBlank() && artistForSearch.isNotBlank()) {
                    if(wantExplicit==true)add("$titleForSearch $artistForSearch uncensored")
                    add("$titleForSearch $artistForSearch")
                    if (albumForSearch.isNotBlank() && !albumForSearch.equals(titleForSearch, ignoreCase = true)) {
                        add("$titleForSearch $artistForSearch $albumForSearch")
                    }
                    add("$artistForSearch $titleForSearch")
                    add("$titleForSearch $artistForSearch official audio")
                }
            }.filter { it.isNotBlank() && !(it.length == 11 && !it.contains(' ')) }
            // Extra phrasings for the video-filter searches (official channel uploads).
            val videoQueries = if (titleForSearch.isNotBlank() && artistForSearch.isNotBlank()) {
                (queries + listOf(
                    "$titleForSearch $artistForSearch official video",
                    "$artistForSearch - $titleForSearch",
                )).distinct()
            } else queries
            return VideoSearchPlan(album, artist, title, queries, videoQueries)
        }

        // Preserve identity scoring and ordering within the requested content edition. Video-filter
        // fallbacks are LAZY: launching 7+ competing fallback requests while the
        // song catalogue is still being searched slows the common path and can
        // trigger rate limits. Start them concurrently only if the first stage fails.
        val combined = filter == YouTube.SearchFilter.FILTER_SONG
        val videoSearches = HashMap<String, kotlinx.coroutines.Deferred<List<SongItem>>>()
        val primarySearches = HashMap<String, kotlinx.coroutines.Deferred<List<SongItem>>>()

        suspend fun searchHits(q: String, f: YouTube.SearchFilter): List<SongItem> =
            sharedYouTubeSearch(q, f, forPlayback || previewSearch ||
                (query == currentRequest && playbackResolving), memo, excludedVideos,
                variant = q != searchText || f == YouTube.SearchFilter.FILTER_VIDEO,
                owner = query, playing = { query == currentRequest && playbackResolving || visibleStories.containsKey(query) }).filterNot { it.id in excludedVideos }

        val (_, plan, initialHits) = try { kotlinx.coroutines.supervisorScope {
            val searches = primarySearches
            fun primaryQueries(p: VideoSearchPlan) = if (combined) p.queries else p.videoQueries
            fun launchPlan(p: VideoSearchPlan) {
                primaryQueries(p).forEach { q -> if (q !in searches) searches[q] = scope.async(start = kotlinx.coroutines.CoroutineStart.LAZY) { searchHits(q, filter) } }
                if (combined) {
                    p.videoQueries.forEach { q ->
                        if (q !in videoSearches) videoSearches[q] = scope.async(start = kotlinx.coroutines.CoroutineStart.LAZY) { searchHits(q, YouTube.SearchFilter.FILTER_VIDEO) }
                    }
                }
            }

            val metadataDeferred = async {
                try { if (metadataLookup != null) metadataLookup() else ensureSpotifyMatchMetadata(query) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) { Log.w(TAG, "Metadata preparation failed", failure); null }
            }
            // Metadata can change searchText while the lazy jobs are waiting. Never run
            // the new query under the old key or send the new text twice.
            val initialText = searchText
            searches[initialText] = scope.async(start = kotlinx.coroutines.CoroutineStart.LAZY) { searchHits(initialText, filter) }
            // Background work can wait for edition metadata, avoiding a discarded
            // request when the final query gains an explicit label.
            if ((forPlayback || previewSearch) && wantExplicit != null) searches.getValue(searchText).start()
            if (combined) videoSearches[initialText] = scope.async(start = kotlinx.coroutines.CoroutineStart.LAZY) { searchHits(initialText, YouTube.SearchFilter.FILTER_VIDEO) }
            // Prepare alternatives from known metadata without starting redundant requests.
            val knownPlan = buildPlan(null)
            launchPlan(knownPlan)
            // Keep every other phrasing lazy until the leading result actually needs it.

            val metadataWaitStarted = android.os.SystemClock.elapsedRealtime()
            val exactMeta = metadataDeferred.await()
            if (forPlayback && currentRequest == query) updateResolveStatus(true, "Buscando grabación en YouTube…")
            wantExplicit=explicitRegistry[query] ?: wantExplicit
            searchText=if(wantExplicit==true)"$baseSearchText explicit" else baseSearchText
            cacheKey=videoCandidateCacheKey(query,filter)
            if (forPlayback) Log.i("SpotidroidStartup", "ytSearch metadataGate=${android.os.SystemClock.elapsedRealtime() - metadataWaitStarted}ms")
            val finalPlan = buildPlan(exactMeta)
            launchPlan(finalPlan)
            primaryQueries(finalPlan).firstOrNull()?.let { searches.getValue(it).start() }
            searches.entries.filter { it.key !in primaryQueries(finalPlan) }.forEach { it.value.cancel() }
            videoSearches.entries.filter { it.key !in finalPlan.videoQueries }.forEach { it.value.cancel() }

            val searchWaitStarted = android.os.SystemClock.elapsedRealtime()
            val allHits = primaryQueries(finalPlan).take(1)
                .flatMap { q -> searches.getValue(q).await() }
                .distinctBy { it.id }
            if (forPlayback) Log.i("SpotidroidStartup", "ytSearch networkGate=${android.os.SystemClock.elapsedRealtime() - searchWaitStarted}ms queries=${primaryQueries(finalPlan).size}")
            Triple(exactMeta, finalPlan, allHits)
        } } catch (failure: Exception) {
            primarySearches.values.forEach { it.cancel() }
            videoSearches.values.forEach { it.cancel() }
            throw failure
        }
        var hits = initialHits
        val searchQueries = plan.queries
        val targetAlbum: String? = plan.album
        val targetArtist: String? = plan.artist
        val targetTitle: String = plan.title
        val queuedSong = boundState?.queue?.value?.firstOrNull { it.url == query }
        val wantSec: Int? = durationRegistry[query]?.let { it / 1000 }
            ?: queuedSong?.durationMs?.toLong()?.takeIf { it > 0 }?.let { (it / 1000).toInt() }
        Log.w(TAG, "MATCH '$query': ${hits.size} raw hits; ${searchQueries.size} available queries (+${videoSearches.size} video-filter queries)")
        logResolution("MATCH '$query': ${hits.size} raw hits")

        val vocalVersions = RecordingSelectionPolicy.VocalVersions(targetTitle, targetAlbum)
        val mixLength = RecordingSelectionPolicy.MixLength(targetTitle, targetAlbum)
        val normalDurationTolerance = maxOf(8, (wantSec ?: 0) / 20)

        class Evaluation(
            val ids: List<String>, val loose: SongItem?, val exactFastPath: Boolean = false,
            val winner: MatchCandidate? = null, val scored: List<MatchCandidate> = emptyList(),
        ) {
            val editionRank get() = winner?.evidence?.editionRank ?: ContentEditionPolicy.UNKNOWN
        }

        fun rankedStage(scored: List<MatchCandidate>): List<MatchCandidate> {
            val editions = ContentEditionPolicy.preferred(scored) { it.evidence.editionRank }
            val stage = editions.minOfOrNull { it.stage } ?: return emptyList()
            return editions.filter { it.stage == stage }
                .sortedWith(compareByDescending<MatchCandidate> { it.score }.thenBy { it.index })
        }

        val expectedArtistsList = (targetArtist ?: "").split(artistSplitRegex)
            .map { artistKey(it) }
            .filter { it.isNotEmpty() }
        val fullArtistKey = artistKey(targetArtist ?: "")
        val primaryArtistKey = expectedArtistsList.firstOrNull() ?: artistKey(baseSearchText)
        val targetArtistKeys = (listOf(primaryArtistKey, fullArtistKey) + expectedArtistsList)
            .filter { it.isNotEmpty() }
            .toSet()

        val cleanTargetTitleForMatch = cleanLyricsTitleForMatch(targetTitle)
        val target = parseTitle(cleanTargetTitleForMatch, targetArtistKeys)
        val targetAlbumKey = albumKey(targetAlbum)
        val targetTitleFlags = versionFlags(target.decorations) + fullTitleFlags(cleanTargetTitleForMatch)
        val targetRecordingFlags = recordingIdentityFlags(target.decorations) + fullTitleFlags(cleanTargetTitleForMatch)
        val targetAlbumFlags = if (isPlainSingleAlbum(targetAlbum, target.baseKey)) emptySet() else albumFlags(targetAlbum)
        val expectedFlags = targetTitleFlags
        val targetIsCompilation = targetAlbum?.let { compilationRegex.containsMatchIn(it.lowercase()) } ?: false

        val targetHasFeat = featMarkerRegex.containsMatchIn(target.decorations.lowercase())
        val targetCoreKey = target.baseKey.replace(remixSuffixRegex, "")
        val targetIsRadioEdit = radioEditRegex.containsMatchIn(target.decorations)
        val targetR = targetRecordingFlags - "language"
        val targetTitleR = targetTitleFlags - "language"
        val targetStrongAlbumFlags = targetAlbumFlags intersect strongFlags
        val targetDecoration = decorationKey(target.decorations)

        // Per-resolution facts only. Identity keys keep distinct responses with the same video ID separate.
        class CandidateFacts(item: SongItem) {
            val cleanTitle = cleanLyricsTitleForMatch(item.title)
            val ugc = item.musicVideoType == "MUSIC_VIDEO_TYPE_UGC"
            val official = item.musicVideoType == "MUSIC_VIDEO_TYPE_OMV" || item.musicVideoType == "MUSIC_VIDEO_TYPE_ATV"
            val officialVideo = !ugc && (item.musicVideoType == "MUSIC_VIDEO_TYPE_OMV" ||
                officialMusicVideoRegex.containsMatchIn(item.title))
            private val ordinalPrefix = cleanTitle.split(dashSplitRegex, limit = 2).takeIf { it.size == 2 }
                ?.first()?.takeIf { RecordingSelectionPolicy.sameOrdinalArtist(it, targetArtist.orEmpty()) }
            private fun isArtistAlias(name: String): Boolean =
                !ugc && expectedArtistsList.size == 1 && (official || ordinalPrefix != null) &&
                    RecordingSelectionPolicy.sameOrdinalArtist(name, targetArtist.orEmpty())

            val hasPrimaryArtistPrefix = cleanTitle.split(dashSplitRegex, limit = 2).let {
                it.size == 2 && sameArtist(artistKey(it.first()), primaryArtistKey)
            }

            val title = parseTitle(cleanTitle, if (ordinalPrefix != null &&
                item.artists.any { isArtistAlias(it.name) }) targetArtistKeys + artistKey(ordinalPrefix) else targetArtistKeys)
            val artists = item.artists.map { if (isArtistAlias(it.name)) primaryArtistKey else artistKey(it.name) }
                .filter { it.isNotEmpty() }
            val artistTitle = artistKey(item.title)
            val fullTitle = Normalizer.normalize(item.title.lowercase(), Normalizer.Form.NFD)
                .replace(diacriticsRegex, "").replace(nonAlnumRegex, "")
            val hasFeat = featMarkerRegex.containsMatchIn(title.decorations.lowercase())
            val core = title.baseKey.replace(remixSuffixRegex, "")
            val titleFlags = versionFlags(title.decorations) + fullTitleFlags(cleanTitle)
            val recordingFlags = recordingIdentityFlags(title.decorations) + fullTitleFlags(cleanTitle)
            val albumName = item.album?.name
            val albumFlags = if (isPlainSingleAlbum(albumName, title.baseKey)) emptySet() else albumFlags(albumName)
            val radioEdit = radioEditRegex.containsMatchIn(title.decorations)
            val albumKey = albumKey(albumName)
            val officialTitle = officialUploadMarkerRegex.containsMatchIn(item.title)
            val rejectedVocals = vocalVersions.rejects(item.title, item.album?.name, item.artists.joinToString { it.name })
            val rejectedMix = mixLength.rejects(item.title, item.album?.name)
            val unknownDecoration = hasUnknownDecoration(title.decorations)
            val decoration = decorationKey(title.decorations)
        }
        val candidateFacts = java.util.IdentityHashMap<SongItem, CandidateFacts>()

        fun evaluate(
            hits: List<SongItem>,
            filter: YouTube.SearchFilter,
            relaxArtistRequirement: Boolean = false,
            record: Boolean = true,
        ): Evaluation {
            val isSongFilter = filter == YouTube.SearchFilter.FILTER_SONG
            val tightTol = if (isSongFilter) maxOf(5, (wantSec ?: 0) / 40) else maxOf(7, (wantSec ?: 0) / 35)
            val wideTol = normalDurationTolerance

            if (forPlayback && wantSec == null) logResolution("⚠ Spotify duration unavailable: matching by album/title only")
            if (VERBOSE_MATCH_DIAGNOSTICS) Log.d(TAG, "==================================================")
            if (VERBOSE_MATCH_DIAGNOSTICS) Log.d(TAG, "▶ MATCHING '$query' [filter=${filter.value}]")
            if (VERBOSE_MATCH_DIAGNOSTICS) Log.d(TAG, "▶ TARGET: title='${target.baseKey}' flags=$expectedFlags | artist='$primaryArtistKey' | album='$targetAlbumKey'")
            if (VERBOSE_MATCH_DIAGNOSTICS) Log.d(TAG, "▶ TARGET: duration=${wantSec}s (tight ±${tightTol}s, wide ±${wideTol}s) | explicit=$wantExplicit")
            if (VERBOSE_MATCH_DIAGNOSTICS) Log.d(TAG, "--------------------------------------------------")
            if (record) logResolution("▶ MATCHING target='${target.baseKey}' by '$primaryArtistKey' (want ${wantSec}s)")

            val exactCandidates = HashSet<String>()
            val scored = ArrayList<MatchCandidate>()
            // Same artist + same title but failing flags/duration: only usable as a last resort on video search.
            val looseMatches = ArrayList<SongItem>()
            hits.forEachIndexed { index, item ->
                val editionRank=ContentEditionPolicy.rank(wantExplicit,item.explicit,item.title,item.album?.name,targetTitle,targetAlbum)
                if(editionRank==ContentEditionPolicy.REJECT_CLEAN) {
                    if (record && forPlayback) logResolution("Skipping clean/censored edition: '${item.title}'")
                    return@forEachIndexed
                }
                val facts = candidateFacts.getOrPut(item) { CandidateFacts(item) }
                if (facts.rejectedVocals) {
                    if (record && forPlayback) logResolution("Skipping incompatible vocal version: '${item.title}'")
                    return@forEachIndexed
                }
                if (facts.rejectedMix) {
                    if (record && forPlayback) logResolution("Skipping unrequested extended mix: '${item.title}'")
                    return@forEachIndexed
                }
                val cand = facts.title
                val candArtistKeys = facts.artists
                val titleArtistKey = facts.artistTitle
                // Full title key (brackets kept): a remixer / extra artist credited only in the title,
                // e.g. "All Night (Alan Walker Remix)" by Lauren Jauregui, Steve Aoki, still counts as present.
                val fullTitleKey = facts.fullTitle
                // `artistKey` strips the "ft./feat. X" tail, so "PYNNO - Still Miss You ft. Kali J" (re-upload
                // by a channel that is not either artist) never counted as crediting "Kali J". A video
                // with official-source evidence and the primary artist prefix may credit all performers
                // in the title even when its uploader is the label. Other uploads need the relaxed pass.
                val exactUploadCredits = requireTrustedAlternative && expectedArtistsList.isNotEmpty() &&
                    facts.hasPrimaryArtistPrefix && item.artists.none { coverArtistRegex.containsMatchIn(it.name.lowercase()) } &&
                    expectedArtistsList.drop(1).all { expected ->
                        candArtistKeys.any { sameArtist(it, expected) } ||
                            (expected.length >= 4 && fullTitleKey.contains(expected))
                    }
                val artistsCreditedInTitle = exactUploadCredits || expectedArtistsList.isNotEmpty() && (
                        expectedArtistsList.all { expected ->
                            expected.length >= 4 && titleArtistKey.contains(expected)
                        } || ((relaxArtistRequirement || facts.officialVideo && facts.hasPrimaryArtistPrefix) &&
                            expectedArtistsList.all { expected ->
                            expected.length >= 4 && fullTitleKey.contains(expected)
                        }))
                val allExpectedArtistsPresent = expectedArtistsList.size <= 1 || artistsCreditedInTitle ||
                        expectedArtistsList.all { expected ->
                            candArtistKeys.any { candidate ->
                                sameArtist(candidate, expected)
                            } || (expected.length >= 4 && fullTitleKey.contains(expected))
                        }

                // Keep the strict multi-artist check during normal matching. Only the
                // explicit last-resort pass may relax it, so the normal 99% path is unchanged.
                val artistRequirementOk = relaxArtistRequirement || allExpectedArtistsPresent
                val artistExact = artistRequirementOk && (
                        candArtistKeys.any { sameArtist(it, primaryArtistKey) || sameArtist(it, fullArtistKey) } ||
                                (fullArtistKey.isNotEmpty() && sameArtist(candArtistKeys.joinToString(""), fullArtistKey)) ||
                                artistsCreditedInTitle
                        )
                val artistPartial = !artistExact && allExpectedArtistsPresent && item.artists.any { a ->
                    val k = artistKey(a.name)
                    primaryArtistKey.length >= 4 && k.length >= 4 &&
                            (k.contains(primaryArtistKey) || primaryArtistKey.contains(k)) &&
                            !coverArtistRegex.containsMatchIn(a.name.lowercase())
                }

                val candExtraArtists = if (artistsCreditedInTitle) emptyList() else candArtistKeys.filter { k ->
                    k !in targetArtistKeys && !targetArtistKeys.any { t ->
                        t.length >= 4 && k.length >= 4 && (k.contains(t) || t.contains(k))
                    }
                }
                val candHasFeat = facts.hasFeat
                val featEq = candExtraArtists.isEmpty() &&
                        (!candHasFeat || targetHasFeat || expectedArtistsList.size >= 2)
                val artistOk = artistExact && featEq
                val candidateCoreKey = facts.core
                // El match por prefijo existe para sufijos remix ("All Night Alan Walker Remix") y colas
                // neutras ("... Official Audio"). NO debe aceptar colas arbitrarias como
                // "... in Blades of Glory" o "... Bass cover TAB": son otros vídeos/grabaciones.
                val prefixTitleEq = candidateCoreKey.length >= 10 && targetCoreKey.length >= 10 && run {
                    val longer = if (candidateCoreKey.length >= targetCoreKey.length) candidateCoreKey else targetCoreKey
                    val shorter = if (candidateCoreKey.length >= targetCoreKey.length) targetCoreKey else candidateCoreKey
                    longer.startsWith(shorter) && (
                            candidateCoreKey != cand.baseKey || targetCoreKey != target.baseKey ||
                                    neutralTitleTailRegex.matches(longer.removePrefix(shorter))
                            )
                }
                val titleEq = cand.baseKey.isNotEmpty() && (cand.baseKey == target.baseKey || prefixTitleEq)
                val candTitleFlags = facts.titleFlags
                val candRecordingFlags = facts.recordingFlags
                val candAlbumName = facts.albumName
                val candAlbumFlags = facts.albumFlags
                val candFlags = candTitleFlags
                val candidateIsRadioEdit = facts.radioEdit
                val editSubtypeEq = !targetIsRadioEdit || candidateIsRadioEdit
                val titleFlagsEq = candTitleFlags - "language" == targetTitleR && editSubtypeEq
                val recordingFlagsEq =
                    candRecordingFlags - "language" == targetR && editSubtypeEq
                val allFlagsEq = candFlags - "language" == targetTitleR && editSubtypeEq
                val strongAlbumEq = (candAlbumFlags intersect strongFlags) == targetStrongAlbumFlags

                val itemDur = item.duration
                val durDiff: Int? = if (wantSec != null && itemDur != null) abs(wantSec - itemDur) else null
                val tightOk = durDiff == null || durDiff <= tightTol
                val wideOk = durDiff == null || durDiff <= wideTol
                val explicitOk = editionRank!=ContentEditionPolicy.REJECT_CLEAN
                val explicitMatch = wantExplicit == null || item.explicit == wantExplicit
                val lastResortOk = durDiff == null || durDiff <= maxOf(15, (wantSec ?: 0) / 10)

                val candAlbumKey = facts.albumKey
                val albumEq = targetAlbumKey.isNotEmpty() && candAlbumKey == targetAlbumKey

                val candR = candRecordingFlags - "language"
                val onlyEditDiff = "edit" !in targetR && (candR - targetR) == setOf("edit") && (targetR - candR).isEmpty()
                val editBase = artistOk && titleEq && !recordingFlagsEq && onlyEditDiff && explicitOk
                val albumAnchored = editBase && albumEq && (durDiff == null || durDiff <= tightTol)
                val durationAnchored = editBase && durDiff != null && durDiff <= 3
                val editAnchored = albumAnchored || durationAnchored

                // Prefer official/label-style YouTube Music recordings very slightly.
                // MUSIC_VIDEO_TYPE_UGC is the important negative signal here: it usually means
                // a user-uploaded video rather than the artist/label's catalogued recording.
                // Null is left neutral because many normal song results do not expose the type.
                val isUgcUpload = facts.ugc
                val isOfficialMusicType = facts.official
                val hasOfficialTitleMarker = facts.officialTitle
                // Spotify suele traer la versión single/radio y YouTube la del álbum/vídeo (±15%):
                // una grabación OFICIAL con esa diferencia es mejor que cualquier UGC "cercano en duración".
                val officialLooseOk = durDiff == null || durDiff <= maxOf(20, (wantSec ?: 0) * 15 / 100)
                val officialRecordingOk = artistOk && titleEq && recordingFlagsEq && strongAlbumEq && explicitOk &&
                        !isUgcUpload && (isOfficialMusicType || hasOfficialTitleMarker) && officialLooseOk

                // Target is a "(2015 Remastered)" / "- Remaster" release but YouTube only has the original
                // upload under the plain title. Same recording for playback purposes: the ONLY flag difference
                // allowed is "remaster" missing on the candidate. Used exclusively as the last-resort stage 8
                // (and only in the relaxed pass), so exact remaster matches and every existing stage win first.
                val remasterFallbackOk = "remaster" in targetR && "remaster" !in candR &&
                        candR == targetR - "remaster" && editSubtypeEq &&
                        artistOk && titleEq && strongAlbumEq && lastResortOk

                val officialCoCredits = relaxArtistRequirement && isOfficialMusicType && !isUgcUpload &&
                    cand.baseKey == target.baseKey && recordingFlagsEq && strongAlbumEq && explicitOk &&
                    durDiff != null && durDiff <= 3 && run {
                        val expected = expectedArtistsList.map(::artistComparisonKey).toSet()
                        val credited = candArtistKeys.map(::artistComparisonKey).toSet()
                        RecordingSelectionPolicy.corroboratedCredits(
                            expected.size, expected.count { it in credited }, credited.size,
                        )
                    }

                val stage = when {
                    albumAnchored -> 1
                    artistOk && titleEq && recordingFlagsEq && explicitOk && tightOk -> 1
                    durationAnchored -> 2
                    artistOk && titleEq && recordingFlagsEq && strongAlbumEq && explicitOk && tightOk -> 2
                    artistOk && titleEq && recordingFlagsEq && explicitOk && albumEq && wideOk -> 3
                    artistPartial && titleEq && recordingFlagsEq && explicitOk &&
                            wantSec != null && durDiff != null && durDiff <= 3 -> 4
                    officialRecordingOk -> 5
                    artistOk && titleEq && recordingFlagsEq && strongAlbumEq && explicitOk && lastResortOk -> 6
                    artistOk && titleEq && recordingFlagsEq && strongAlbumEq && lastResortOk -> 7
                    relaxArtistRequirement && remasterFallbackOk -> 8
                    officialCoCredits -> 9
                    else -> 99
                }

                var score = if (artistExact) 30 else 10
                if (durDiff != null) {
                    score += when {
                        durDiff <= 1 -> 30
                        durDiff <= 2 -> 26
                        durDiff <= 3 -> 20
                        durDiff <= 5 -> 10
                        else -> 2
                    }
                }
                if (durDiff != null) {
                    if (albumEq) {
                        score += when {
                            durDiff <= 1 -> 6
                            durDiff <= 3 -> 6
                            durDiff <= 5 -> 4
                            else -> 0
                        }
                    } else if (targetAlbumKey.length >= 4 && candAlbumKey.length >= 4 &&
                        (candAlbumKey.contains(targetAlbumKey) || targetAlbumKey.contains(candAlbumKey))
                    ) {
                        score += 3
                    } else if (candAlbumKey.isNotEmpty() && !targetIsCompilation &&
                        compilationRegex.containsMatchIn((candAlbumName ?: "").lowercase())
                    ) {
                        score -= 8
                    }
                } else if (candAlbumKey.isNotEmpty() && !targetIsCompilation &&
                    compilationRegex.containsMatchIn((candAlbumName ?: "").lowercase())
                ) {
                    score -= 8
                }
                if (durDiff == null && albumEq) {
                    if (albumAnchored) score += 35
                    else if (recordingFlagsEq) score += 15
                }
                if (targetTitleFlags.isEmpty() && cand.decorations.isBlank()) score += 3
                // Lyric-video / with-lyrics labels were already removed from title comparison;
                // do not penalize them as a source/version difference.

                // (isUgcUpload / isOfficialMusicType / hasOfficialTitleMarker se calculan arriba, antes del `when`.)

                if (artistExact && isOfficialMusicType) score += OFFICIAL_SOURCE_BONUS
                if (artistExact && hasOfficialTitleMarker) score += OFFICIAL_TITLE_BONUS

                if (!editAnchored && facts.unknownDecoration && facts.decoration != targetDecoration) score -= 40
                score += if (explicitMatch) 8 else -8

                if (VERBOSE_MATCH_DIAGNOSTICS) Log.d(TAG, "  -> '${item.title}' by ${item.artists.joinToString { it.name }} | album='${candAlbumName ?: ""}' | ${itemDur}s | explicit=${item.explicit}")
                if (VERBOSE_MATCH_DIAGNOSTICS) Log.d(TAG, "     artist=${if (artistExact) "exact" else if (artistPartial) "partial" else "no"} extraArtists=$candExtraArtists feat=$candHasFeat titleEq=$titleEq flags=$candFlags recordingFlags=$candRecordingFlags recordingEq=$recordingFlagsEq durDiff=$durDiff albumEq=$albumEq ytType=${item.musicVideoType} ugc=$isUgcUpload officialType=$isOfficialMusicType officialTitle=$hasOfficialTitleMarker -> stage=$stage score=$score")
                if (stage < 99) {
                    if (filter == YouTube.SearchFilter.FILTER_SONG && com.music.spotui.audio.PlaybackLoadingPolicy.exactCandidate(
                            stage, artistExact, cand.baseKey.isNotEmpty() && cand.baseKey == target.baseKey,
                            candRecordingFlags == targetRecordingFlags && editSubtypeEq,
                            albumEq, strongAlbumEq, explicitMatch && wantExplicit != null, durDiff,
                            isOfficialMusicType, isUgcUpload)) exactCandidates.add(item.id)
                    if (record) StreamSelections.candidate(query,StreamSelectionInfo(item.id,item.title,item.artists.joinToString {it.name},
                        score,stage,item.explicit,
                        "Title=$titleEq; artist=$artistOk; album=$albumEq; recording flags=$recordingFlagsEq; " +
                            "duration=${itemDur}s (target=${wantSec}s, difference=${durDiff}s); edition rank=$editionRank; Spotify explicit=$wantExplicit"))
                    val officialIdentity = artistOk && cand.baseKey == target.baseKey && recordingFlagsEq &&
                        strongAlbumEq && officialLooseOk && (isOfficialMusicType || facts.officialVideo)
                    val corroboratedUpload = requireTrustedAlternative &&
                        RecordingSelectionPolicy.corroboratesDurationAlternative(
                            artistOk && cand.baseKey == target.baseKey, recordingFlagsEq && strongAlbumEq,
                            facts.unknownDecoration, durDiff,
                        )
                    val trustedRecording = officialIdentity || corroboratedUpload
                    val weakExplicit = !item.explicit && !isOfficialMusicType && !facts.officialVideo &&
                        candAlbumName.isNullOrBlank() &&
                        RecordingSelectionPolicy.weakExplicitLabel(item.title)
                    val evidence = RecordingSelectionPolicy.Evidence(durDiff, editionRank, trustedRecording, weakExplicit)
                    scored.add(MatchCandidate(item, stage, score, index, evidence, facts.officialVideo))
                    if (VERBOSE_MATCH_DIAGNOSTICS) logResolution("  -> '${item.title}' (${itemDur}s) -> stage $stage, score $score")
                }
                else if (artistExact && titleEq) looseMatches.add(item)
            }

            if (VERBOSE_MATCH_DIAGNOSTICS) Log.d(TAG, "--------------------------------------------------")

            val eligible = if (requireTrustedAlternative) scored.filter {
                it.evidence.trustedRecording && it.evidence.editionRank <= maxEditionRank
            } else scored
            val ranked = rankedStage(eligible)
            val original = ranked.firstOrNull()
            if (original != null) {
                val chosen = if (original.evidence.weakExplicit) rankedStage(eligible.filter {
                    RecordingSelectionPolicy.canReplace(original.evidence, it.evidence, wideTol, it.officialVideo)
                }).ifEmpty { ranked } else ranked
                val best = chosen.first()
                val bestStage = best.stage
                if (record && forPlayback) logResolution("YouTube match: '${best.item.title}' | ${best.item.artists.joinToString { it.name }} | album='${best.item.album?.name ?: ""}' | ${best.item.duration}s vs ${wantSec}s | stage $bestStage")
                if (record) Log.w(TAG, "✅ WINNER: '${best.item.title}' (stage $bestStage, score ${best.score}, ID: ${best.item.id})")
                if (VERBOSE_MATCH_DIAGNOSTICS) Log.d(TAG, "==================================================")

                val ids = if (best === original) chosen else chosen.take(2) + ranked
                return Evaluation(ids.map { it.item.id }.distinct(), null, best.item.id in exactCandidates, best, eligible)
            }

            if (record && forPlayback) logResolution("YouTube: no candidate matched (${hits.size} hits, want ${wantSec}s, album '${targetAlbum ?: ""}')")
            if (record) Log.w(TAG, "❌ NO SUITABLE CANDIDATES for '$query' (see per-candidate lines above)")
            if (VERBOSE_MATCH_DIAGNOSTICS) Log.d(TAG, "==================================================")
            return Evaluation(emptyList(), looseMatches.firstOrNull())
        }

        fun cacheAndReturn(ids: List<String>): List<String> {
            // A partial response may be usable now, but must not freeze a degraded
            // candidate list in the persistent cache after a refused search.
            if (previewSearch || bypassCache || fresh || startedRestricted || startingFailures != searchRecovery.failureCount) return ids
            synchronized(resolutionCacheLock) {
                if (resolutionCacheGeneration == epoch) {
                    videoCandidatesCache[cacheKey] = ids
                    appCtx?.let { ctx -> com.music.spotui.data.preferences.setCachedVideoIds(ctx, cacheKey, ids) }
                }
            }
            return ids
        }

        fun needsVideo(match: Evaluation): Boolean =
            match.ids.isEmpty() || wantExplicit == true && match.editionRank == ContentEditionPolicy.UNKNOWN ||
                match.winner?.let { RecordingSelectionPolicy.shouldCheckVideo(it.evidence, normalDurationTolerance) } == true

        fun closerVideo(primary: Evaluation, video: Evaluation): List<MatchCandidate> {
            val winner = primary.winner ?: return emptyList()
            return rankedStage(video.scored.filter {
                RecordingSelectionPolicy.canReplace(winner.evidence, it.evidence, normalDurationTolerance, it.officialVideo)
            })
        }

        suspend fun decide(): List<String> {
            val first = if (hits.isNotEmpty()) evaluate(hits, filter) else Evaluation(emptyList(), null)
            if (first.exactFastPath) return cacheAndReturn(first.ids)
            val videoFallbackEnabled = appCtx?.let { com.music.spotui.data.preferences.isVideoFallbackEnabled(it) } != false
            if (warmAudio != null) first.ids.firstOrNull()?.let(warmAudio)
            // Ambiguous/missing first results still run the complete original plan and ranking.
            val remainingQueries = if (combined) plan.queries else plan.videoQueries
            remainingQueries.forEach { primarySearches.getValue(it).start() }
            hits = remainingQueries.flatMap { primarySearches.getValue(it).await() }.distinctBy { it.id }
            // An identical ordered list of the very same objects has already been scored.
            val primary = if (sameSearchHits(initialHits, hits)) first
                else if (hits.isNotEmpty()) evaluate(hits, filter) else Evaluation(emptyList(), null)
            if (primary.ids.isNotEmpty() && !(combined && videoFallbackEnabled && needsVideo(primary))) {
                return cacheAndReturn(primary.ids)
            }

            val videoHits = if (combined && (!requireTrustedAlternative || videoFallbackEnabled)) {
                if (forPlayback && currentRequest == query) updateResolveStatus(true, "Comparando versiones de vídeo…")
                // Search video alternatives after a miss or ambiguous explicit-edition metadata.
                plan.videoQueries.forEach { q -> videoSearches.getValue(q).start() }
                val orderedHits = LinkedHashMap<String, SongItem>()
                var warmedVideo = false
                for (q in plan.videoQueries) {
                    val response = try {
                        videoSearches.getValue(q).await()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        emptyList()
                    }
                    val previousSize = orderedHits.size
                    response.forEach { orderedHits.putIfAbsent(it.id, it) }
                    if (warmAudio != null && !warmedVideo && orderedHits.size > previousSize) {
                        val prefix = evaluate(orderedHits.values.toList(), YouTube.SearchFilter.FILTER_VIDEO, record = false)
                        val possible = closerVideo(primary, prefix).firstOrNull()?.item?.id
                            ?: prefix.ids.firstOrNull()?.takeIf {
                                primary.ids.isEmpty() || prefix.editionRank < primary.editionRank
                            }
                        if (possible != null) {
                            warmAudio(possible)
                            warmedVideo = true
                        }
                    }
                }
                orderedHits.values.toList()
            } else emptyList()
            Log.w(TAG, "MATCH '$query': no song-catalogue match, ${videoHits.size} video-filter hits")
            val video = if (videoHits.isNotEmpty()) evaluate(videoHits, YouTube.SearchFilter.FILTER_VIDEO) else Evaluation(emptyList(), null)
            val better = closerVideo(primary, video)
            if (better.isNotEmpty()) {
                if (forPlayback) logResolution("YouTube: official recording corroborated by title, credits and duration")
                return cacheAndReturn((better.take(2).map { it.item.id } + primary.ids).distinct())
            }
            if (primary.ids.isNotEmpty() && video.editionRank >= primary.editionRank) {
                return cacheAndReturn(primary.ids)
            }
            if (video.ids.isNotEmpty()) {
                if (forPlayback) logResolution("YouTube: matched through video search (official upload)")
                return cacheAndReturn(video.ids)
            }

            // Last resort: retry the actual matcher once, but only now relax the
            // requirement that every Spotify artist must also be credited by YouTube.
            // This preserves the strict path and only rescues cases such as
            // "Fugees, Ms. Lauryn Hill" -> YouTube "Fugees".
            val relaxedHits = (hits + videoHits).distinctBy { it.id }
            val relaxed = if (relaxedHits.isNotEmpty()) {
                evaluate(relaxedHits, YouTube.SearchFilter.FILTER_VIDEO, relaxArtistRequirement = true)
            } else Evaluation(emptyList(), null)
            if (relaxed.ids.isNotEmpty()) return cacheAndReturn(relaxed.ids)

            if (requireTrustedAlternative) return emptyList()

            val last = video.loose ?: primary.loose
            ?: if (ALLOW_BLIND_LAST_RESORT) (hits+videoHits).firstOrNull {
                val facts = candidateFacts.getOrPut(it) { CandidateFacts(it) }
                !facts.rejectedVocals && !facts.rejectedMix &&
                    ContentEditionPolicy.rank(wantExplicit,it.explicit,it.title,it.album?.name,targetTitle,targetAlbum)!=ContentEditionPolicy.REJECT_CLEAN
            } else null
            if (last != null) {
                if (forPlayback) logResolution("YouTube last-resort match: '${last.title}' | ${last.artists.joinToString { it.name }}")
                Log.w(TAG, "⚠️ LAST RESORT WINNER: '${last.title}' (ID: ${last.id})")
                return cacheAndReturn(listOf(last.id))
            }
            return emptyList()
        }

        return try {
            decide().also { result ->
                Log.i("SpotidroidStartup", "ytCandidates total=${android.os.SystemClock.elapsedRealtime() - matchStartedAt}ms " +
                    "matches=${result.size} primaryHits=${hits.size} queries=${searchQueries.size}")
            }
        } finally {
            primarySearches.values.forEach { it.cancel() }
            videoSearches.values.forEach { it.cancel() }
        }
    }

    private suspend fun resolveYtPlayback(
        query: String,
        audioQuality: com.metrolist.music.constants.AudioQuality,
        appContext: Context,
        forPlayback: Boolean = false,
        metadataLookup: (suspend () -> TrackMatchMetadata?)? = null,
        savedLink: SongLinkEdit? = null,
        fresh: Boolean = false,
        preview: Boolean = false,
        searchRound: SearchRound<SongItem>? = null,
    ): YTPlayerUtils.PlaybackData? {
        lastYtFailureReason = null
        val connectivityManager =
            appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val audioWarmup = PlaybackWarmup<String>(CoroutineScope(currentCoroutineContext())) { id ->
            withTimeoutOrNull(20_000L) {
                YTPlayerUtils.playerResponseForPlayback(id, audioQuality = audioQuality,
                    connectivityManager = connectivityManager).getOrNull()
            }
        }
        val warmAudio: ((String) -> Unit)? =
            if (forPlayback || preview || currentRequest == query && playbackResolving ||
                query == prefetchTargets.firstOrNull() && !com.music.spotui.data.preferences.PodcastResumeStore.isEpisode(query))
                audioWarmup::start else null
        val tried = mutableSetOf<String>()
        val rejectedRecordings = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        fun streamDurationMs(playback: YTPlayerUtils.PlaybackData): Long? =
            playback.format.approxDurationMs?.toLongOrNull()?.takeIf { it > 0 }
                ?: playback.videoDetails?.lengthSeconds?.toLongOrNull()?.takeIf { it > 0 }?.times(1_000L)

        suspend fun tryIds(
            ids: List<String>,
            skipValidation: Boolean = false,
            requiredDurationMs: Long? = null,
            seen: MutableSet<String> = tried,
        ): Pair<String, YTPlayerUtils.PlaybackData>? {
            val uniqueIds = ids.filter { it.isNotBlank() }.distinct().filter { seen.add(it) }
            if (uniqueIds.isEmpty()) return null
            audioWarmup.retain(uniqueIds)
            val slots = if (skipValidation || warmAudio == null) 2 else 3
            return orderedFirstNotNull(uniqueIds, parallelism = slots,
                thirdDelayMs = if (slots == 3) 250L else 0L) { videoId, index ->
                        if (forPlayback && currentRequest == query && playbackResolving) {
                            updateResolveStatus(true, "Resolving YouTube stream ${index + 1}/${uniqueIds.size}...")
                        }
                        try {
                            YTPlayerUtils.playerResponseForPlayback(
                                videoId = videoId,
                                audioQuality = audioQuality,
                                connectivityManager = connectivityManager,
                                skipValidation = skipValidation,
                            ).onFailure { error ->
                                lastYtFailureReason = error.message ?: "Stream failed"
                                Log.w(TAG, "stream failed for $videoId (${error.message}) — trying next candidate for: ${searchTextForPlayback(query)}")
                            }.getOrNull()?.let { playback ->
                                val resolvedTitle = playback.videoDetails?.title.orEmpty()
                                val target = metadataRegistry[query]
                                val recordedTitle = StreamSelections.candidateInfo(query, videoId)?.title.orEmpty()
                                if (!skipValidation && target != null && resolvedTitle.isNotBlank() &&
                                    RecordingSelectionPolicy.rejectsResolvedTitle(
                                        target.title, target.album, recordedTitle, resolvedTitle, explicitRegistry[query],
                                    )) {
                                    rejectedRecordings.add(videoId)
                                    if (forPlayback) logResolution("Rejected $videoId: YouTube returned a different recording label: $resolvedTitle")
                                    null
                                } else if (requiredDurationMs != null &&
                                    !RecordingSelectionPolicy.matchesAudioDuration(requiredDurationMs, streamDurationMs(playback))) {
                                    null
                                } else videoId to playback
                            }
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            lastYtFailureReason = error.message ?: "Stream failed"
                            Log.w(TAG, "stream failed for $videoId (${error.message}) — trying next candidate for: ${searchTextForPlayback(query)}", error)
                            null
                        }
            }
        }

        fun commitChoice(
            resolved: Pair<String, YTPlayerUtils.PlaybackData>,
            mode: String,
            referenceDurationMs: Long? = null,
        ): YTPlayerUtils.PlaybackData {
            storySelections.resolved(preview, resolved.second.streamUrl, resolved.first) {
                renewing.remove(query)
                resolved.second.format.contentLength?.let { resolvedLengths[query] = it }
                StreamSelections.resolved(appContext, query, resolved.first, mode,
                    referenceDurationMs = referenceDurationMs,
                    streamDurationMs = referenceDurationMs?.let { streamDurationMs(resolved.second) })
            }
            return resolved.second
        }
        // An explicit YouTube URL (including watch URLs with list/index parameters) is a
        // user-selected video, not a search query. Resolve that exact video ID first and do
        // not silently replace it with a different search result if stream resolution fails.
        // This also prevents the whole URL from being sent to YouTube.search(), which can
        // return an unrelated video and makes playlist links appear to open the wrong item.
        val isExplicitYouTubeLink = (query.contains("youtube.com", ignoreCase = true) ||
                query.contains("youtu.be", ignoreCase = true) ||
                query.contains("youtube-nocookie.com", ignoreCase = true))
        if (isExplicitYouTubeLink) {
            val directVideoId = videoIdFromYouTubeLink(query)
            if (directVideoId.isNullOrBlank()) {
                lastYtFailureReason = "Invalid YouTube link: couldn't extract video ID"
                Log.e(TAG, "Invalid explicit YouTube link; refusing search fallback: $query")
                return null
            }
            Log.d(TAG, "Resolving explicit YouTube link directly: videoId=$directVideoId")
            // Explicit user choice: do not reject the video because it differs
            // from Spotify's automatically matched title/duration.
            tryIds(listOf(directVideoId), skipValidation = true)?.let { return commitChoice(it, "Exact YouTube link / episode") }
            lastYtFailureReason = lastYtFailureReason ?: "Couldn't resolve the stream for linked video $directVideoId"
            Log.e(TAG, "Explicit YouTube video failed to resolve; not substituting another video: $directVideoId")
            return null
        }

        val freshRound = if (fresh) searchRound ?: java.util.concurrent.ConcurrentHashMap<SearchRequest, List<SongItem>>() else null
        val metadata = metadataLookup ?: { ensureSpotifyMatchMetadata(query, appContext) }
        val allowVideos = com.music.spotui.data.preferences.isVideoFallbackEnabled(appContext)

        suspend fun selectPlayable(resolved: Pair<String, YTPlayerUtils.PlaybackData>): YTPlayerUtils.PlaybackData {
            val reference = if ((trackIdRegistry[query] ?: spotifyTrackIdForPlayback(query)) != null &&
                query !in approxDurationQueries && query !in editedMatchQueries
            ) expectedDurationMs(query) else null
            val actual = streamDurationMs(resolved.second)
            if (reference == null || !RecordingSelectionPolicy.hasExtraAudio(reference, actual)) {
                return commitChoice(resolved, "Automatic", reference)
            }

            if (forPlayback) logResolution("Checking for the same recording without extra audio: ${actual}ms vs ${reference}ms")
            val chosenInfo = StreamSelections.candidateInfo(query, resolved.first)
            val chosenEdition = ContentEditionPolicy.rank(
                explicitRegistry[query], chosenInfo?.explicit == true,
                chosenInfo?.title ?: resolved.second.videoDetails?.title.orEmpty(), null,
                metadataRegistry[query]?.title.orEmpty(), metadataRegistry[query]?.album,
            )
            val checked = mutableSetOf(resolved.first)
            suspend fun findMatchingDuration(filter: YouTube.SearchFilter): Pair<String, YTPlayerUtils.PlaybackData>? = tryIds(
                resolveVideoCandidates(query, filter, forPlayback = forPlayback,
                    bypassCache = true, fresh = fresh, metadataLookup = metadata,
                    excludedVideos = checked + rejectedRecordings, warmAudio = null,
                    previewSearch = preview, freshRound = freshRound,
                    requireTrustedAlternative = true, maxEditionRank = chosenEdition).take(3),
                requiredDurationMs = reference, seen = checked,
            )

            val exact = try {
                withTimeoutOrNull(6_000L) {
                    findMatchingDuration(YouTube.SearchFilter.FILTER_SONG)
                        ?: if (allowVideos) findMatchingDuration(YouTube.SearchFilter.FILTER_VIDEO) else null
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w(TAG, "Duration comparison search failed; keeping playable recording", failure)
                null
            }
            return commitChoice(exact ?: resolved, "Automatic", reference)
        }
        try {
            val savedVideo = savedLink?.videoId
            // The same tap already selected this recording. A rejected CDN signature
            // is not a new play, even in search-each-time mode.
            val renewal = if (savedVideo != null) null else renewing.get(query)
            if (renewal != null && StreamSelections.get(appContext, query)?.videoId == renewal) {
                tryIds(listOf(renewal))?.let { return commitChoice(it, "Automatic", expectedDurationMs(query)) }
            }
            if (savedVideo != null) {
                tryIds(listOf(savedVideo))?.let { return commitChoice(it, "Google Drive", expectedDurationMs(query)) }
                // A failed extraction alone does not establish that the saved recording is wrong.
                if (!preview && savedVideo in rejectedRecordings) forgetDriveLink(query, driveLinkKey(query), savedLink)
            }
            // If search is unavailable, the last matched recording can still yield fresh audio.
            // Never revive an old override, edited identity, rejected ID, or incompatible edition.
            suspend fun previousMatch(): YTPlayerUtils.PlaybackData? {
                if (fresh || query in editedMatchQueries || savedVideo != null) return null
                val previous = StreamSelections.get(appContext, query) ?: return null
                val id = previous.reusableVideo(explicitRegistry[query]) ?: return null
                val resolved = tryIds(listOf(id)) ?: return null
                return commitChoice(resolved, "Automatic", expectedDurationMs(query))
            }
            if (searchRecovery.recovering || searchRecovery.deferPreload()) previousMatch()?.let { return it }
            val candidates = resolveVideoCandidates(query, forPlayback = forPlayback, metadataLookup = metadata, fresh = fresh,
                warmAudio = warmAudio, previewSearch = preview, freshRound = freshRound)
            tryIds(candidates.take(3))?.let { return selectPlayable(it) }
            if (candidates.isEmpty() && searchRecovery.recovering) previousMatch()?.let { return it }
            if (!allowVideos) {
                Log.w(TAG, "song candidates exhausted and video fallback disabled for: ${searchTextForPlayback(query)}")
                return null
            }
            Log.w(TAG, "song candidates exhausted, trying video search for: ${searchTextForPlayback(query)}")
            suspend fun tryVideoSearch(bypassCache: Boolean): Pair<String, YTPlayerUtils.PlaybackData>? = tryIds(
                resolveVideoCandidates(query, YouTube.SearchFilter.FILTER_VIDEO, forPlayback = forPlayback,
                    bypassCache = bypassCache, fresh = fresh, metadataLookup = metadata, excludedVideos = rejectedRecordings,
                    warmAudio = warmAudio, previewSearch = preview, freshRound = freshRound).take(3),
            )

            val excludedBeforeVideoSearch = rejectedRecordings.size
            tryVideoSearch(bypassCache = excludedBeforeVideoSearch > 0)?.let { return selectPlayable(it) }
            if (rejectedRecordings.size > excludedBeforeVideoSearch) {
                // Search responses can hide edition labels. Re-rank once with the
                // rejected recordings removed to reveal the legitimate lower stages.
                tryVideoSearch(bypassCache = true)?.let { return selectPlayable(it) }
            }
            if (tried.isEmpty()) previousMatch()?.let { return it }
            Log.e(TAG, "All YouTube candidates failed for: ${searchTextForPlayback(query)}")
            return null
        } finally {
            audioWarmup.close()
        }
    }

    private fun buildAudioAttributes() =
        androidx.media3.common.AudioAttributes.Builder()
            .setContentType(androidx.media3.common.C.AUDIO_CONTENT_TYPE_MUSIC)
            .setUsage(androidx.media3.common.C.USAGE_MEDIA)
            .build()

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private data class PlayerAudioComponents(
        val player: ExoPlayer,
        val filter: com.music.spotui.audio.CrossfadeFilterAudioProcessor,
        val equalizer: com.music.spotui.audio.EqualizerAudioProcessor,
        val normalizer: com.music.spotui.audio.VolumeNormalizationAudioProcessor,
    )

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun createPlayerWithFilter(
        context: Context,
        handleBecomingNoisy: Boolean,
    ): PlayerAudioComponents {
        val filter = com.music.spotui.audio.CrossfadeFilterAudioProcessor()
        val equalizer = com.music.spotui.audio.EqualizerAudioProcessor().apply {
            enabled = com.music.spotui.data.preferences.isEqualizerEnabled(context)
            setBandGains(com.music.spotui.data.preferences.getEqualizerBandGains(context))
        }
        val normalizer = com.music.spotui.audio.VolumeNormalizationAudioProcessor().apply {
            val normMode = com.music.spotui.data.preferences.getAudioNormalizationMode(context)
            enabled = normMode != com.music.spotui.data.preferences.NormalizationMode.OFF
            mode = normMode
        }
        val renderers = object : androidx.media3.exoplayer.DefaultRenderersFactory(context) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): androidx.media3.exoplayer.audio.AudioSink =
                androidx.media3.exoplayer.audio.DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessorChain(
                        androidx.media3.exoplayer.audio.DefaultAudioSink.DefaultAudioProcessorChain(
                            filter, equalizer, normalizer,
                        ),
                    ).build()
        }
        val loadControl = androidx.media3.exoplayer.DefaultLoadControl.Builder()
            .setPrioritizeTimeOverSizeThresholds(true)
            .setBufferDurationsMs(
                90_000,
                600_000,
                650, // Keep a small reserve against jitter on the first network read.
                2_500 // Resume promptly after a network interruption.
            )
            .build()

        val p = ExoPlayer.Builder(context)
            .setMediaSourceFactory(
                androidx.media3.exoplayer.source.DefaultMediaSourceFactory(
                    com.music.spotui.deezer.DeezerAwareDataSourceFactory(createResilientDataSourceFactory(context)),
                    androidx.media3.extractor.DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true)
                ).setLoadErrorHandlingPolicy(com.music.spotui.audio.MusicLoadErrorPolicy {
                    !com.music.spotui.data.preferences.PodcastResumeStore.isEpisode(currentRequest)
                }),
            )
            .setLoadControl(loadControl)
            .setRenderersFactory(renderers)
            .setAudioAttributes(buildAudioAttributes(), /* handleAudioFocus = */ false)
            .setHandleAudioBecomingNoisy(handleBecomingNoisy)
            .setWakeMode(androidx.media3.common.C.WAKE_MODE_LOCAL)
            .build()
        p.addListener(object : androidx.media3.common.Player.Listener {
            private fun publishKnownTimeline() {
                if(p!==player || playbackResolving || p.duration<=0L)return
                cachedDurationMs=p.duration
                com.music.spotui.sync.CloudPlayback.playbackChanged()
            }
            override fun onTimelineChanged(timeline:androidx.media3.common.Timeline,reason:Int) {publishKnownTimeline()}
            override fun onPlaybackStateChanged(playbackState:Int) {
                if (p === player && playbackState == ExoPlayer.STATE_BUFFERING) {
                    queueWriters.forEach { it() }
                }
                if (p === player && playbackState == ExoPlayer.STATE_ENDED && loadedQuery == currentRequest) {
                    temporaryAudio.ended(currentRequest)
                    pruneTemporaryAudio()
                }
                if(playbackState==androidx.media3.common.Player.STATE_READY)publishKnownTimeline()
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) {
                    publishKnownTimeline()
                    if (p === player && loadedQuery == currentRequest) {
                        temporaryAudio.playing(currentRequest)
                        pruneTemporaryAudio()
                        fillCurrentMusic(p)
                    }
                }
                val generation = playbackGeneration.get()
                if (isPlaying && p === player && loadedQuery == currentRequest &&
                    startupTapAtMs > 0L && measuredStartupGeneration != generation) {
                    measuredStartupGeneration = generation
                    recordPlayedDriveLink(currentRequest, metaTitle, metaArtist)
                    Log.i("SpotidroidStartup", "tapToAudio=${android.os.SystemClock.elapsedRealtime() - startupTapAtMs}ms source=$currentSource")
                }
            }
        })
        return PlayerAudioComponents(p, filter, equalizer, normalizer)
    }

    private fun recordPlayedDriveLink(query: String, title: String, artist: String) {
        val ctx = appCtx ?: return
        val owner = com.music.spotui.sync.GoogleDeviceSync.status.value.uid
        if (owner.isBlank()) return
        val key = driveLinkKey(query) ?: return
        val manual = currentSource == "Alternative YouTube"
        if (!manual && !com.music.spotui.data.preferences.useSongLinks(ctx)) return
        val failed = ignoredDriveLinks[query]
        val saved = SharedSongLinks.get(key)
        val duration = expectedDurationMs(query) ?: player?.duration?.takeIf { it > 0 } ?: 0L
        val track = SongLinkTrack(key, title, artist, duration)
        if (saved != null && saved != failed) {
            SharedSongLinks.fillDuration(owner, key, saved, duration)
            return
        }
        if (!currentSource.startsWith("YouTube") && !manual) return
        scope.launch {
            StreamSelections.get(ctx, query)?.videoId?.let {
                SharedSongLinks.record(track, it, manual = manual, owner = owner, replaceFailed = failed)
            }
        }
    }

    private fun ensurePlayer(context: Context) {
        appCtx = context.applicationContext
        if (player == null) {
            val comp = createPlayerWithFilter(context, handleBecomingNoisy = true)
            player = comp.player
            currentPlayerFilter = comp.filter
            currentPlayerEqualizer = comp.equalizer
            currentPlayerNormalizer = comp.normalizer
            onPlayerCreated?.invoke(comp.player)
        }
    }

    // Podcast audio and video are rendered by the SAME Media3 player and clock.
    // Only a podcast currently loaded by SongPlayer may enter audiovisual mode.
    private var podcastOriginalAudioItem: androidx.media3.common.MediaItem? = null
    private var podcastAvPlayer: ExoPlayer? = null
    private var podcastAvQuery: String? = null

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun enablePodcastVideo(
        context: Context, videoUrl: String, videoMime: String, isMuxed: Boolean
    ): Boolean {
        if (Looper.myLooper() != Looper.getMainLooper()) return false
        val p = player ?: return false
        if (loadedQuery?.startsWith("yt_ep:") != true || playbackResolving) return false
        val original = if (podcastAvPlayer === p) podcastOriginalAudioItem
            else p.currentMediaItem
        if (original?.localConfiguration == null || isMuxed) return false
        val wasPlaying = p.playWhenReady
        val at = p.currentPosition.coerceAtLeast(0L)
        return runCatching {
            val dataSource = com.music.spotui.deezer.DeezerAwareDataSourceFactory(
                createResilientDataSourceFactory(context.applicationContext)
            )
            val factory = androidx.media3.exoplayer.source.DefaultMediaSourceFactory(dataSource)
            val videoItem = androidx.media3.common.MediaItem.Builder()
                .setUri(videoUrl).setMimeType(videoMime)
                .setMediaId(original.mediaId).setMediaMetadata(original.mediaMetadata).build()
            // Keep the original, language-correct audio stream even if YouTube
            // offers a muxed video. Video-only tracks have no second audio clock.
            val source = androidx.media3.exoplayer.source.MergingMediaSource(
                true, factory.createMediaSource(original), factory.createMediaSource(videoItem)
            )
            podcastOriginalAudioItem = original
            podcastAvPlayer = p
            podcastAvQuery = loadedQuery
            p.setMediaSource(source, at)
            p.prepare()
            p.playWhenReady = wasPlaying
            true
        }.getOrElse {
            android.util.Log.e(TAG, "Cannot enable merged podcast A/V; restoring audio", it)
            podcastOriginalAudioItem = null
            podcastAvPlayer = null
            podcastAvQuery = null
            runCatching {
                p.setMediaItem(original, at)
                p.prepare()
                p.playWhenReady = wasPlaying
            }
            false
        }
    }

    /** Keep merged audio/video media source alive while the UI is audio-only.
     * Toggling video tracks does not change the audio stream or transport clock. */
    fun suspendPodcastVideo() {
        enablePodcastVideoTrack(false)
    }

    /** Re-enable the prepared video source of the SAME episode without reload.
     * No reuse is possible if another episode has replaced the media item. */
    fun resumePodcastVideo(videoId: String): Boolean {
        if (Looper.myLooper() != Looper.getMainLooper()) return false
        val p = player ?: return false
        val query = loadedQuery ?: return false
        if (!query.startsWith("yt_ep:$videoId") ||
            query != podcastAvQuery || podcastAvPlayer !== p ||
            podcastOriginalAudioItem == null || playbackResolving || p.mediaItemCount == 0 ||
            p.playbackState == ExoPlayer.STATE_IDLE) return false
        return true // Surface hand-off enables the video track when attached.
    }

    /** Without a visible video surface ExoPlayer won't select/download video tracks. */
    fun enablePodcastVideoTrack(enabled: Boolean) {
        onPlayerThread {
            val p = player ?: return@onPlayerThread
            if (podcastAvPlayer !== p) return@onPlayerThread
            val updated = p.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, !enabled)
                .build()
            if (updated != p.trackSelectionParameters) p.trackSelectionParameters = updated
        }
    }

    fun disablePodcastVideo() {
        onPlayerThread {
            val original = podcastOriginalAudioItem
            val oldPlayer = podcastAvPlayer
            val originalQuery = podcastAvQuery
            podcastOriginalAudioItem = null
            podcastAvPlayer = null
            podcastAvQuery = null
            if (original != null && oldPlayer === player && originalQuery == loadedQuery &&
                (player?.currentMediaItem?.mediaId == original.mediaId ||
                 player?.currentMediaItem == null)) {
                val p = player ?: return@onPlayerThread
                val at = p.currentPosition.coerceAtLeast(0L)
                val wasPlaying = p.playWhenReady
                runCatching {
                    p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, false)
                        .build()
                    p.setMediaItem(original, at)
                    p.prepare()
                    p.playWhenReady = wasPlaying
                }.onFailure { android.util.Log.w(TAG, "Failed restoring audio-only podcast", it) }
            }
        }
    }

    /** Read-only identity check for the optional video decoder. Never resolves,
     * searches or changes playback; prevents stale video after track changes. */
    fun isPodcastEpisodeLoaded(videoId: String): Boolean {
        val query = loadedQuery ?: return false
        return query.startsWith("yt_ep:$videoId|") && currentRequest == query &&
            !playbackResolving && player != null
    }

    val exoPlayer: ExoPlayer? get() = player

    fun setPreferredAudioDevice(deviceInfo: android.media.AudioDeviceInfo?) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            onPlayerThread { setPreferredAudioDevice(deviceInfo) }
            return
        }
        try {
            player?.setPreferredAudioDevice(deviceInfo)
            secondaryPlayer?.setPreferredAudioDevice(deviceInfo)
        } catch (e: Exception) {
        }
    }

    fun ensureCreated(context: Context) {
        onPlayerThread { ensurePlayer(context.applicationContext) }
    }

    /**
     * Optional: call once at app start. Opens the disk media cache (SQLite + folder scan) and
     * builds the ExoPlayer ahead of the first play so that work is not on the first song's path.
     */
    fun warmUp(context: Context) {
        val appContext = context.applicationContext
        appCtx = appContext
        scope.launch {
            runCatching { mediaCache(appContext) }
            runCatching { purgeLegacyMatchCachesOnce(appContext) }
            withContext(Dispatchers.Main) { runCatching { ensurePlayer(appContext) } }
        }
    }

    @Volatile var onPlayerCreated: ((ExoPlayer) -> Unit)? = null

    fun isPlaying(): Boolean {
        if (webPlaybackActive()) return SpotifyWebPlayer.isPlaying
        return if (Looper.myLooper() == Looper.getMainLooper()) player?.isPlaying ?: false
        else boundState?.playingState?.value == true
    }

    internal fun deferCatalogSearch(): Boolean =
        isPlaybackStartupBusy() || searchRecovery.remainingMs() > 0 || searchRecovery.deferPreload()

    fun isPreparingTrack(): Boolean = playbackResolving && playWhenResolved
    fun isPlaybackStartupBusy(): Boolean = com.music.spotui.audio.PlaybackLoadingPolicy.deferBackgroundWork(
        playWhenResolved, playbackResolving, boundState?.isBuffering?.value == true)
    fun isPreparingPodcastEpisode(videoId: String): Boolean = com.music.spotui.audio.PlaybackLoadingPolicy.preparingSameEpisode(
        currentRequest, videoId, isPreparingTrack())

    /** Decorative work yields until resolution and the initial audio buffer settle. */
    suspend fun awaitAudioStartup() {
        // Selection updates metadata just before playSong marks the new request busy.
        kotlinx.coroutines.yield()
        while (withContext(Dispatchers.Main.immediate) {
            com.music.spotui.sync.CloudPlayback.remotePlaying() == null &&
                (playbackResolving || (playWhenResolved && player?.playbackState == ExoPlayer.STATE_BUFFERING))
        }) delay(75L)
    }
    /** Main-thread media3 state check for conservative visual-only prebuffer. */
    fun hasAudioHeadroom(): Boolean = player?.let {
        it.playbackState == ExoPlayer.STATE_READY && it.totalBufferedDuration >= 5_000L
    } == true

    fun isResolvingOrPlaying(): Boolean {
        if (isCrossfading) return true
        if (webPlaybackActive()) return SpotifyWebPlayer.isPlaying
        if (playWhenResolved && playbackResolving) return true
        // Only consult ExoPlayer on its application thread.
        if (Looper.myLooper() != Looper.getMainLooper()) {
            return playWhenResolved && boundState?.playingState?.value == true
        }
        return player?.let {
            (it.isPlaying || it.playWhenReady) &&
                it.playbackState != ExoPlayer.STATE_IDLE &&
                it.playbackState != ExoPlayer.STATE_ENDED
        } ?: false
    }

    fun webPlaybackActive(): Boolean {
        if (!webPlayerEnabled || !spotifyWebPlaybackSelected) return false
        val ctx = appCtx ?: return false
        return com.music.spotui.data.preferences.isWebPlaybackEnabled(ctx) &&
                SpotifyWebPlayer.canPlay &&
                com.music.spotui.data.api.SpotifySession.spDc(ctx).isNotBlank()
    }

    @Volatile private var restoreQuery: String? = null
    @Volatile private var restorePositionMs: Long = 0L

    fun setRestorePoint(query: String, positionMs: Long) {
        if (query.isBlank()) return
        restoreQuery = query
        restorePositionMs = positionMs.coerceAtLeast(0L)
        // loadedQuery changes only when the decoder really prepares that source.
    }

    fun play() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            onPlayerThread { play() }
            return
        }
        if(com.music.spotui.sync.CloudPlayback.route("play"))return
        val visibleState=boundState
        val visibleTrack=visibleState?.let {it.queue.value.getOrNull(it.currentQueueIndex())}
        val desired=visibleTrack?.url?.takeIf {it.isNotBlank()}?:visibleState?.songUrl?.value.orEmpty()
        if(currentRequest.isNotBlank() && desired.isNotBlank() && desired!=currentRequest) {
            registerTracksForResolution(visibleState?.queue?.value.orEmpty())
            visibleTrack?.let {setNowPlayingMeta(it.title,it.singer,it.coverUri)}
            playSong(desired,appCtx?:com.music.spotui.MyApplication.instance,visibleTrack?.id?.let {"song/$it"})
            return
        }
        if (webPlaybackActive()) { SpotifyWebPlayer.resume(); return }

        val ctx = appCtx ?: com.music.spotui.MyApplication.instance.applicationContext.also {
            appCtx = it
        }
        // A Play tap while YouTube is still resolving must not start a second
        // resolution request. It only changes the desired playback state, and
        // still requests audio focus before allowing the stream to start.
        if (playbackResolving) {
            if (!ensurePlaybackFocus(ctx)) {
                boundState?.updatePlayingState(false)
                return
            }
            playWhenResolved = true
            publishPlaybackIntent()
            return
        }

        val active = player
        // Closing Spotidroid from Recents stops/releases ExoPlayer, but its singleton
        // CurrentSongState can survive with the track still shown in the UI.
        // A Media3 player with no item (or STOPPED/ENDED) cannot play by just
        // calling play(): rebuild the source for the track the user sees.
        if (active == null || active.mediaItemCount == 0 || loadedQuery != currentRequest ||
            active.playbackState == ExoPlayer.STATE_IDLE ||
            active.playbackState == ExoPlayer.STATE_ENDED) {
            val state = boundState
            val currentId = state?.songId?.value
            val displayedUrl = state?.songUrl?.value.orEmpty()
            val queuedSong = state?.queue?.value?.firstOrNull {
                currentId != null && currentId != 0 && it.id == currentId
            } ?: state?.queue?.value?.firstOrNull {
                displayedUrl.isNotBlank() && it.url == displayedUrl
            }
            val persisted = com.music.spotui.data.preferences.loadLastPlayback(ctx)
            val songUrl = queuedSong?.url?.takeIf { it.isNotBlank() }
                ?: displayedUrl.takeIf { it.isNotBlank() }
                ?: restoreQuery?.takeIf { it.isNotBlank() }
                ?: persisted?.first?.url?.takeIf { it.isNotBlank() }
            if (songUrl != null) {
                // Prefer an explicit seek/restore point; otherwise use the
                // persisted position only when it belongs to this exact track.
                val seekMs = when {
                    restoreQuery == songUrl -> restorePositionMs
                    persisted?.first?.url == songUrl -> persisted.second
                    else -> 0L
                }
                if (seekMs > 0L) setRestorePoint(songUrl, seekMs)
                val songId = queuedSong?.id ?: persisted?.first?.takeIf { it.url == songUrl }?.id
                android.util.Log.i("SpotidroidLifecycle", "resume_unprepared_player restoring=${songId ?: "unknown"}")
                playSong(songUrl, ctx, songId?.takeIf { it != 0 }?.let { "song/$it" })
                return
            }
            android.util.Log.w("SpotidroidLifecycle", "resume_unprepared_player no_track_to_restore")
            boundState?.updatePlayingState(false)
            return
        }

        if (!ensurePlaybackFocus(ctx)) {
            boundState?.updatePlayingState(false)
            return
        }
        playWhenResolved = true
        // When an existing track is switching sources, its resolver will start
        // playback when ready; never resume the old ExoPlayer media item.
        if (currentRequest.isNotBlank() && currentRequest != loadedQuery) return
        active.play()
    }

    fun recordAudibleState(playing: Boolean) {
        val ctx = appCtx ?: return
        if (!webPlaybackActive()) ListeningRecorder.sample(ctx, playing, player?.duration ?: 0L)
    }

    fun repeatListeningSession() {
        recordAudibleState(false)
        val state = boundState ?: return
        state.queue.value.getOrNull(state.currentQueueIndex())?.let { ListeningRecorder.begin(it) }
    }

    fun pause() {
        if (clearingPlaybackCache) resumeAfterCacheClear = false
        appCtx?.let { com.music.spotui.data.preferences.PodcastResumeStore.flush(it) }
        if (Looper.myLooper() != Looper.getMainLooper()) {
            onPlayerThread { pause() }
            return
        }
        if(com.music.spotui.sync.CloudPlayback.route("pause"))return
        recordAudibleState(false)
        cancelCrossfade()
        playbackResolving = false
        playWhenResolved = false
        releasePlaybackFocus()
        publishPlaybackIntent()
        releaseWakeLock("spotui:pause")
        if (webPlaybackActive()) { appCtx?.let { ListeningRecorder.sample(it, false, SpotifyWebPlayer.durationMs) }; SpotifyWebPlayer.pause(); return }
        player?.let {
            it.playWhenReady = false
            appCtx?.let { ctx ->
                val pos = it.currentPosition
                if (pos > 0) com.music.spotui.data.preferences.saveLastPosition(ctx, pos)
            }
        }
    }

    fun stop() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            onPlayerThread { stop() }
            return
        }
        recordAudibleState(false)
        cancelCurrentFill()
        foregroundPlaybackJob?.cancel()
        foregroundPlaybackJob = null
        autofillJob?.cancel()
        autofillJob = null
        videoMetadataWarmupJob?.cancel()
        videoMetadataWarmupJob = null
        videoMetadataWarmupId = null
        playbackGeneration.incrementAndGet()
        playbackResolving = false
        spotifyWebPlaybackSelected = false
        pendingSeekQuery = null
        playWhenResolved = false
        cancelCrossfade()
        releasePlaybackFocus()
        publishPlaybackIntent()
        releaseWakeLock("spotui:stop")
        player?.stop()
        loadedQuery = null
        currentRequest = ""
        discardTemporaryAudio()
        stablePositionQuery = null
        stablePositionMs = 0L
    }

    internal fun cancelWorkAfterTaskDismissal() {
        cancelSleepTimer()
        prefetchTargets = emptySet()
        queueSearchRounds.clear()
        preloadStates.value = emptyMap()
        prefetchJobs.values.forEach { it.cancel() }
        streamResolutions.cancelAll()
        podcastPlayback.cancelAll()
        val downloads = synchronized(downloadLock) {
            downloadBatches.values.toList() + downloadJobs.values.toList()
        }
        downloads.forEach { it.cancel() }
        val connections = activeDownloadConnections.values.toList()
        if (connections.isNotEmpty()) scope.launch(Dispatchers.IO) {
            connections.forEach { it.disconnect() }
        }
    }

    fun togglePlay() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            onPlayerThread { togglePlay() }
            return
        }
        com.music.spotui.sync.CloudPlayback.remotePlaying()?.let { if(it)pause()else play();return }
        if (webPlaybackActive()) {
            if (SpotifyWebPlayer.isPlaying) pause() else play()
            return
        }
        // After an explicit close, Media3 may retain playWhenReady=true but
        // have no prepared media. Treat that as a new Play request, not Pause.
        val active = player
        if (active == null || active.mediaItemCount == 0 ||
            active.playbackState == ExoPlayer.STATE_IDLE ||
            active.playbackState == ExoPlayer.STATE_ENDED) {
            play()
        } else if (active.playWhenReady) {
            pause()
        } else {
            play()
        }
    }

    // Autofill is service-owned: it continues when there is no PlayerScreen/ViewModel.
    // Exactly one low-priority network job at a time; never contend during stream resolution.
    private var lastStartPrefetchKey: String? = null
    private var lastQueuePreloadAt=0L
    private var autofillJob: Job? = null
    private var autofillSeed: String? = null
    private var lastAutofillAttemptAt = 0L
    private fun scheduleAutofill(context: Context) {
        val state = boundState ?: return
        if (state.repeat.value != RepeatMode.OFF || playbackResolving) return
        val snapshot = state.queue.value
        val index = state.currentQueueIndex()
        if (index < 0 || index < snapshot.size - 1) return
        val seed = snapshot[index]
        val now = SystemClock.elapsedRealtime()
        val retryDelay = if (com.music.spotui.data.preferences.PodcastResumeStore.isEpisode(seed.url))
            45_000L else 90_000L
        if (autofillSeed == seed.url && now - lastAutofillAttemptAt < retryDelay) return
        if (autofillJob?.isActive == true && autofillSeed == seed.url) return
        if (autofillJob?.isActive == true) return
        autofillSeed = seed.url
        lastAutofillAttemptAt = now
        Log.i("SpotidroidAutofill", "Scheduling episode radio for ${seed.url.substringBefore('|')}")
        autofillJob = scope.launch {
            // Audio is already READY before this is triggered. Short wait keeps
            // episode radio out of the critical audio connection handshake.
            delay(if (com.music.spotui.data.preferences.PodcastResumeStore.isEpisode(seed.url)) 250L else 1_500L)
            // Some history paths restore the same ID with a different display
            // suffix after '|'. Only compare the canonical stream identity.
            if (playbackResolving ||
                loadedQuery?.substringBefore('|') != seed.url.substringBefore('|')) return@launch
            val results = PlaybackAutofill.suggest(context.applicationContext, seed, snapshot)
            if (results.isEmpty()) {
                Log.w("SpotidroidAutofill", "No related episodes returned for ${seed.url.substringBefore('|')}")
                return@launch
            }
            withContext(Dispatchers.Main) {
                val live = boundState ?: return@withContext
                val q = live.queue.value
                if (live.songUrl.value != seed.url || q.lastOrNull()?.url != seed.url ||
                    live.repeat.value != RepeatMode.OFF) return@withContext
                val ids = q.mapTo(HashSet()) { it.url.substringBefore('|') }
                val additions = results.filter { it.url.substringBefore('|') !in ids }
                if (additions.isEmpty()) return@withContext
                live.updateQueue(q + additions, isManualEdit = true)
                Log.i("SpotidroidAutofill", "Extended queue by ${additions.size} from ${seed.title}")
                // A recommendation returned after the track ended: resume on the
                // next item, without restarting the ended episode/track.
                if (player?.playbackState == ExoPlayer.STATE_ENDED && currentRequest == seed.url) {
                    val generation = playbackGeneration.get()
                    mainHandler.postDelayed({
                        if (confirmedEnd(generation) && live.repeat.value == RepeatMode.OFF &&
                            live.queue.value.getOrNull(live.currentQueueIndex())?.url == seed.url)
                            next(context.applicationContext)
                    }, 100L)
                }
            }
        }
    }

    @Volatile private var lastAdvanceTimestamp = 0L

    fun next(context: Context, immediate:Boolean=false) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            onPlayerThread { next(context.applicationContext,immediate) }
            return
        }
        if(com.music.spotui.sync.CloudPlayback.route("next"))return
        val now = SystemClock.elapsedRealtime()
        if (!immediate && now - lastAdvanceTimestamp < 1000L) {
            android.util.Log.w(TAG, "next: ignored rapid duplicate advance request")
            return
        }
        lastAdvanceTimestamp = now
        val state = boundState
        if (state == null) {
            android.util.Log.w(TAG, "next: boundState is null")
            return
        }
        val q = state.queue.value
        if (q.isEmpty()) {
            android.util.Log.w(TAG, "next: queue is empty")
            return
        }
        val curId = state.songId.value
        val cur = state.currentQueueIndex().coerceIn(0, q.size - 1)
        android.util.Log.d(TAG, "next: cur=$cur q.size=${q.size} repeat=${state.repeat.value} curId=$curId")
        val nextIdx: Int
        if (cur < q.size - 1) {
            nextIdx = cur + 1
        } else {
            if (state.repeat.value == RepeatMode.ALL) {
                nextIdx = 0
            } else {
                android.util.Log.d(TAG, "next: at end; requesting similar content")
                scheduleAutofill(context.applicationContext)
                return
            }
        }
        val song = q[nextIdx]
        android.util.Log.d(TAG, "next: advancing to idx=$nextIdx song=${song.title}")
        state.updateSongState(
            song.coverUri, song.title, song.singer, true,
            song.id, nextIdx, song.album
        )
        playSong(song.url, context, "song/${song.id}")
    }

    private var lastPreviousAt=0L
    fun previous(context: Context, immediate:Boolean=false) {
        if(Looper.myLooper()!=Looper.getMainLooper()) {
            onPlayerThread {previous(context.applicationContext,immediate)}
            return
        }
        if(com.music.spotui.sync.CloudPlayback.route("previous"))return
        val now=SystemClock.elapsedRealtime()
        if(!immediate && now-lastPreviousAt<180L)return
        lastPreviousAt=now
        val state=boundState?:return
        val queue=state.queue.value
        val current=state.currentQueueIndex().coerceAtLeast(0)
        val previous=previousPlaybackIndex(current,queue.size,getCurrentPosition(),state.repeat.value==RepeatMode.ALL)?:return
        if(previous==current) {
            val song=queue.getOrNull(current)?:return
            setRestorePoint(song.url,0L)
            seekTo(0L)
            return
        }
        val song=queue[previous]
        state.updateSongState(song.coverUri,song.title,song.singer,true,song.id,previous,song.album,song.artistIds)
        playSong(song.url,context,"song/${song.id}")
    }

    fun seekTo(position: Long) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            onPlayerThread { seekTo(position) }
            return
        }
        if(com.music.spotui.sync.CloudPlayback.route("seek",position))return
        cancelCrossfade()
        if (webPlaybackActive()) { SpotifyWebPlayer.seekTo(position); return }
        val target = position.coerceAtLeast(0L)
        appCtx?.let { com.music.spotui.data.preferences.saveLastPosition(it, target) }
        com.music.spotui.ui.screens.PodcastVideoSession.seekToAudioPosition(target)
        if (!canSeekLoadedTrack(playbackResolving,player?.currentMediaItem!=null,loadedQuery,currentRequest,
                player?.currentMediaItem?.mediaId,currentMediaId)) {
            pendingSeekQuery = currentRequest
            pendingSeekMs = target
            com.music.spotui.sync.CloudPlayback.playbackChanged()
            return
        }
        musicReserve = null
        // ExoPlayer issues a fresh byte-range request at target; never download the
        // previous timeline to reach it. Existing bytes remain usable in cache.
        stablePositionQuery = currentRequest
        stablePositionMs = target
        pendingSeekQuery=null
        player?.seekTo(target)
        com.music.spotui.sync.CloudPlayback.playbackChanged()
    }

    fun release() {
        cancelCurrentFill()
        if (Looper.myLooper() != Looper.getMainLooper()) {
            onPlayerThread { release() }
            return
        }
        autofillJob?.cancel()
        autofillJob = null
        videoMetadataWarmupJob?.cancel()
        videoMetadataWarmupJob = null
        videoMetadataWarmupId = null
        playbackGeneration.incrementAndGet()
        playbackResolving = false
        playWhenResolved = false
        releasePlaybackFocus()
        positionWatchJob?.cancel()
        cancelCrossfade()
        releaseWakeLock("spotui:release")
        player?.release()
        player = null
        loadedQuery = null
        currentRequest = ""
        discardTemporaryAudio()
        stablePositionQuery = null
        stablePositionMs = 0L
    }

    @Volatile private var cachedDurationMs = 0L
    @Volatile private var cachedPositionMs = 0L

    // Stable, query-scoped playback checkpoint. Player errors may invalidate the
    // media period and reset ExoPlayer.currentPosition BEFORE the error callback.
    // Never reuse the checkpoint for another song or a new explicit play.
    @Volatile private var stablePositionQuery: String? = null
    @Volatile private var stablePositionMs: Long = 0L

    fun positionForStreamRecovery(query: String): Long {
        if (query.isBlank() || loadedQuery != query || stablePositionQuery != query) {
            return getCurrentPosition().coerceAtLeast(0L)
        }
        return maxOf(getCurrentPosition().coerceAtLeast(0L), stablePositionMs)
    }

    // Read on the player UI tick. Never advertise the local buffer for remote playback.
    internal fun bufferedUntil(query: String): Long? {
        if (query.isBlank() || loadedQuery != query || currentRequest != query || playbackResolving ||
            webPlaybackActive() || com.music.spotui.sync.CloudPlayback.remoteDuration() != null) return null
        val p = player ?: return null
        if (p.duration <= 0 || p.currentMediaItem == null) return null
        val scheme = p.currentMediaItem?.localConfiguration?.uri?.scheme
        return if (scheme == "file" || scheme == "content" || cachedMusicKey != null &&
            cachedMusicKey == p.currentMediaItem?.localConfiguration?.customCacheKey) p.duration
        else p.bufferedPosition.coerceIn(0L, p.duration)
    }

    fun getDuration(): Long {
        com.music.spotui.sync.CloudPlayback.remoteDuration()?.let {return it}
        if (webPlaybackActive()) return SpotifyWebPlayer.durationMs
        return if (Looper.myLooper() == Looper.getMainLooper()) player?.duration ?: 0L
        else cachedDurationMs
    }

    internal data class DisplayTimeline(val position: Long, val duration: Long) {
        val fraction get() = if (duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f
    }

    /** UI only. Keep the actual engine clock for recovery, history and device transfers. */
    internal fun displayTimeline(query: String): DisplayTimeline {
        com.music.spotui.sync.CloudPlayback.remoteTimeline(query)?.let { return it }
        if (webPlaybackActive() && currentRequest == query)
            return DisplayTimeline(SpotifyWebPlayer.positionMs, SpotifyWebPlayer.durationMs)
        val active = player
        val loaded = handlesCurrentPlayerOutcome(query) && active != null &&
            active.playbackState != ExoPlayer.STATE_IDLE && active.playbackState != ExoPlayer.STATE_ENDED
        val pending = when {
            pendingSeekQuery == query -> pendingSeekMs
            restoreQuery == query && (!loaded || !playWhenResolved) -> restorePositionMs
            else -> null
        }
        val position = com.music.spotui.audio.PlaybackLoadingPolicy.displayPosition(
            query, currentRequest, loadedQuery, playbackResolving, active?.currentPosition ?: 0L, pending)
        val duration = active?.duration?.takeIf { loaded && it > 0 } ?: expectedDurationMs(query) ?: 0L
        return DisplayTimeline(position, duration)
    }

    fun getCurrentPosition(): Long {
        com.music.spotui.sync.CloudPlayback.remotePosition()?.let {return it}
        if (webPlaybackActive()) return SpotifyWebPlayer.positionMs
        return if (Looper.myLooper() == Looper.getMainLooper()) player?.currentPosition ?: 0L
        else cachedPositionMs
    }

    fun hasPreparedTrack(song:com.music.spotui.data.entity.SongsModel):Boolean {
        if(Looper.myLooper()!=Looper.getMainLooper())return hasPreparedTrack(song.url)
        return isPrepared() && canSeekLoadedTrack(playbackResolving,player?.currentMediaItem!=null,loadedQuery,song.url,
            player?.currentMediaItem?.mediaId,"song/${song.id}")
    }

    fun hasPreparedTrack(query:String):Boolean = loadedQuery==query && currentRequest==query && isPrepared()

    fun isPrepared(): Boolean {
        if (Looper.myLooper() != Looper.getMainLooper()) return cachedDurationMs > 0L
        val playerState = player?.playbackState
        return playerState != null && playerState != ExoPlayer.STATE_IDLE && playerState != ExoPlayer.STATE_ENDED
    }

    private const val CF_LPF_START_HZ = 20000f
    private const val CF_LPF_END_HZ = 200f
    private const val CF_HPF_START_HZ = 2000f
    private const val CF_HPF_END_HZ = 20f
    private const val CF_SIGMOID_K = 6f

    @Volatile private var appCtx: Context? = null
    @Volatile private var boundState: CurrentSongState? = null
    @Volatile private var currentPlayerFilter: com.music.spotui.audio.CrossfadeFilterAudioProcessor? = null
    @Volatile private var currentPlayerEqualizer: com.music.spotui.audio.EqualizerAudioProcessor? = null
    @Volatile private var currentPlayerNormalizer: com.music.spotui.audio.VolumeNormalizationAudioProcessor? = null
    @Volatile private var secondaryPlayer: ExoPlayer? = null
    @Volatile private var secondaryPlayerFilter: com.music.spotui.audio.CrossfadeFilterAudioProcessor? = null
    @Volatile private var secondaryPlayerEqualizer: com.music.spotui.audio.EqualizerAudioProcessor? = null
    @Volatile private var secondaryPlayerNormalizer: com.music.spotui.audio.VolumeNormalizationAudioProcessor? = null
    @Volatile private var isCrossfading = false
    @Volatile private var pendingCrossfadeSong: com.music.spotui.data.entity.SongsModel? = null
    @Volatile private var pendingCrossfadeIndex: Int = -1
    @Volatile private var promotionRequested = false
    @Volatile private var outgoingEndedAtMs = 0L
    @Volatile private var crossfadeJob: kotlinx.coroutines.Job? = null
    @Volatile private var crossfadePreparationJob: kotlinx.coroutines.Job? = null
    @Volatile private var positionWatchJob: kotlinx.coroutines.Job? = null

    internal fun handlesCurrentPlayerOutcome(query: String = currentRequest): Boolean =
        !playbackResolving && query.isNotBlank() && query == currentRequest && query == loadedQuery

    internal fun wantsCurrentAudio(): Boolean = playWhenResolved && !pausedForTransientFocusLoss

    private var retriedEarlyEnd = false

    /** Main thread only. Called by the media session and the fallback watcher. */
    internal fun confirmedEnd(generation: Long = playbackGeneration.get()): Boolean {
        val active = player ?: return false
        val song = currentRequest
        if (!com.music.spotui.audio.PlaybackLoadingPolicy.ownsEnd(
                generation, playbackGeneration.get(), loadedQuery, song, boundState?.songUrl?.value.orEmpty(),
                wantsCurrentAudio(), playbackResolving, active.playbackState == ExoPlayer.STATE_ENDED
            ) || webPlaybackActive() || com.music.spotui.sync.CloudPlayback.remotePlaying() != null) return false
        val item = active.currentMediaItem ?: return false
        if (com.music.spotui.data.preferences.PodcastResumeStore.isEpisode(song) ||
            item.localConfiguration?.uri?.host?.endsWith(".googlevideo.com") != true) return true
        val position = positionForStreamRecovery(song)
        if (!com.music.spotui.audio.PlaybackLoadingPolicy.prematureMusicEnd(position, active.duration)) {
            retriedEarlyEnd = false
            return true
        }
        recordAudioIncident("Fin prematuro · posición " + position + " ms · duración " + active.duration, failure = true)
        if (retriedEarlyEnd) {
            setRestorePoint(song, position)
            finishFailedPlayback(song, "El audio se ha interrumpido. Pulsa reproducir para continuar.")
        } else {
            retriedEarlyEnd = true
            // Reopen the exact item, including its cache key. No new selection.
            active.setMediaItem(item, position)
            active.prepare()
            active.play()
        }
        return false
    }

    internal fun finishFailedPlayback(song: String, message: String?) {
        if (currentRequest != song) return
        positionWatchJob?.cancel()
        playbackResolving = false
        playWhenResolved = false
        player?.playWhenReady = false
        releasePlaybackFocus()
        updateResolveStatus(false)
        boundState?.updateResolveError(message)
        boundState?.updatePlayingState(false)
        publishPlaybackIntent()
    }

    @Volatile var onPlayerSwapped: ((ExoPlayer?, ExoPlayer) -> Unit)? = null

    fun bindState(state: CurrentSongState) { boundState = state;com.music.spotui.sync.CloudPlayback.bind(state) }

    fun updateTrackInQueue(song: com.music.spotui.data.entity.SongsModel, newTitle: String, newArtist: String, newAlbum: String, newCoverUri: String) {
        appCtx?.let {context->
            com.music.spotui.data.api.ResolvedSongArtwork.invalidate(context,song)
            invalidateResolvedStream(song.url,preserveMedia=true)
            StreamSelections.clear(context,song.url)
        }
        boundState?.updateTrackInQueue(song, newTitle, newArtist, newAlbum, newCoverUri)
        if (song.title == newTitle && song.singer == newArtist && song.album == newAlbum)
            appCtx?.let { refreshEditedPreload(song.url, it) }
    }
    @Volatile private var lastAudioIncident = ""
    @Volatile private var lastAudioError = ""
    internal fun recordAudioIncident(event: String, failure: Boolean = false) {
        val line = "[" + resolutionLogClock.get()!!.format(java.util.Date()) + "] " + event
        if (failure) lastAudioError = line else lastAudioIncident = line
    }
    internal suspend fun preloadReport(context:Context):String {
        val snapshot=withContext(Dispatchers.Main) {
            val q=boundState?.queue?.value.orEmpty();val index=boundState?.currentQueueIndex() ?: -1
            val buffered = player?.takeIf { currentRequest.isNotBlank() && loadedQuery == currentRequest }
                ?.let { (it.bufferedPosition - it.currentPosition).coerceAtLeast(0L) } ?: 0L
            Triple(q.drop(index.coerceAtLeast(0)).take(6),
                buffered, player?.takeIf { loadedQuery == currentRequest && remoteMusicKey(it) != null }
                    ?.currentMediaItem?.localConfiguration)
        }
        return buildString {
            appendLine("$currentSource · $currentQuality")
            appendLine("Buffered: ${snapshot.second/1000}s · active preloads: ${prefetchInFlight.size}")
            appendLine(YouTube.transportReport())
            appendLine("Búsquedas de música · peticiones: " + searchCalls.get() +
                " · reutilizadas: " + searchBroker.reused.get() + " · rechazos: " + searchRecovery.failureCount +
                " · espaciadas: " + searchRecovery.pacedCount)
            if (searchRecovery.lastResponse.isNotEmpty()) appendLine("Última incidencia: " +
                searchRecovery.lastResponse + " · espera restante: " + searchRecovery.remainingMs() + " ms")
            appendLine("YouTube Music · WEB_REMIX · renovaciones: " + YouTube.musicGeneration +
                " · última búsqueda: " + lastSearchOutcome)
            appendLine("Consultas de variantes: " + variantCalls.get() +
                " · enlaces sincronizados: " + (if (com.music.spotui.data.preferences.useSongLinks(context)) "sí" else "no"))
            appendLine("Búsquedas de fondo · peticiones: " + searchRecovery.backgroundCount +
                " · rechazos: " + searchRecovery.backgroundRejections +
                " · en espera: " + (if (searchRecovery.deferPreload()) "sí" else "no"))
            appendLine("Recuperación de búsqueda: " + (if (searchRecovery.recovering) "pendiente" else "normal") +
                " · comprobaciones sin respuesta: " + searchRecovery.probeFailures)
            if (searchRecovery.lastRefusal.isNotEmpty()) appendLine("Último rechazo de búsqueda · " + searchRecovery.lastRefusal)
            appendLine(com.music.spotui.providers.PodcastProvider.catalogReport())
            appendLine(YTPlayerUtils.stageReport())
            if (lastAudioError.isNotEmpty()) appendLine(lastAudioError)
            if (lastAudioIncident.isNotEmpty()) appendLine(lastAudioIncident)
            val active = snapshot.third
            val activeKey = active?.customCacheKey
            if (active != null && activeKey != null) {
                val cache = mediaCache(context)
                val size = musicLength(cache, activeKey, active.uri)
                val bytes = cache.getCachedBytes(activeKey, 0, if (size > 0) size else Long.MAX_VALUE)
                val total = if (size > 0) (size / 1024).toString() else "?"
                val state = when {
                    size > 0 && bytes >= size -> "completa"
                    currentFill?.isActive == true -> "cargando"
                    else -> "parcial"
                }
                appendLine("Canción actual en disco: " + bytes / 1024 + " / " + total + " KB · " + state)
            }
            snapshot.first.forEach {song->
                if (activeKey != null && song.url == currentRequest) return@forEach
                val status=preloadStates.value[song.url]
                val writtenKey = status?.cacheKey ?: streamCache[song.url]?.let { playbackCacheKey(song.url, it) }
                val bytes = writtenKey?.let { key ->
                    mediaCache(context).getCachedBytes(key,0,com.music.spotui.audio.QueuePreloadPolicy.MAX_TRACK_BYTES)
                } ?: 0L
                appendLine("${song.title}: ${bytes/1024} KB · ${status?.state ?: "Current / not queued"} · target=${(status?.target ?: 0)/1024} KB")
            }
            val stages = resolutionLogs.toList().takeLast(10)
            if (stages.isNotEmpty()) {
                appendLine()
                stages.forEach { appendLine(it) }
            }
        }
    }
    internal suspend fun debugMatch(song:com.music.spotui.data.entity.SongsModel,context:Context):String {
        registerTracksForResolution(listOf(song))
        alternativeStreamForPlayback(song.url,context)?.let {return "Manual selection: ${it.type}\n${it.value}"}
        awaitAudioStartup()
        val ids=resolveVideoCandidates(song.url,forPlayback=false,bypassCache=true, fresh = !com.music.spotui.data.preferences.useSongLinks(context))
        return ids.take(8).joinToString("\n\n") {id->
            val info=StreamSelections.candidateInfo(song.url,id)
            "https://www.youtube.com/watch?v=$id\nscore=${info?.score} · stage=${info?.stage}\n${info?.criteria.orEmpty()}"
        }.ifBlank {"No matching recording found."}
    }

    fun onNormalizationSettingChanged(context: Context) {
        val normMode = com.music.spotui.data.preferences.getAudioNormalizationMode(context)
        val enabled = normMode != com.music.spotui.data.preferences.NormalizationMode.OFF
        currentPlayerNormalizer?.apply {
            this.enabled = enabled
            this.mode = normMode
        }
        secondaryPlayerNormalizer?.apply {
            this.enabled = enabled
            this.mode = normMode
        }
    }

    fun onEqualizerSettingChanged(context: Context) {
        val enabled = com.music.spotui.data.preferences.isEqualizerEnabled(context)
        val gains = com.music.spotui.data.preferences.getEqualizerBandGains(context)
        currentPlayerEqualizer?.apply {
            this.enabled = enabled
            setBandGains(gains)
        }
        secondaryPlayerEqualizer?.apply {
            this.enabled = enabled
            setBandGains(gains)
        }
    }

    fun isCrossfadeActive(): Boolean = isCrossfading

    private fun sigmoid(t: Float): Float = 1.0f / (1.0f + exp(-CF_SIGMOID_K * (t - 0.5f)))

    private fun expInterpolate(start: Float, end: Float, t: Float): Float {
        if (start <= 0f || end <= 0f) return end
        return exp(ln(start) + (ln(end) - ln(start)) * t).toFloat()
    }

    private val crossfadeTriggered = java.util.concurrent.atomic.AtomicBoolean(false)

    // Main thread only. After handoff A has no session or queue responsibilities.
    private var fadingOut: ExoPlayer? = null

    private fun finishOutgoing(old: ExoPlayer) {
        if (fadingOut !== old) return
        fadingOut = null
        currentPlayerFilter?.enabled = false
        player?.volume = if (focusDucked) 0.2f else 1f
        runCatching { old.release() }
    }

    private fun cancelCrossfade(cancelPreparation: Boolean = true) {
        fadingOut?.let {
            crossfadeJob?.cancel()
            finishOutgoing(it)
        }
        ListeningRecorder.discardIncoming()
        if (cancelPreparation) {
            crossfadePreparationJob?.cancel()
            crossfadePreparationJob = null
        }
        if (!isCrossfading && secondaryPlayer == null) {
            pendingCrossfadeSong = null
            pendingCrossfadeIndex = -1
            promotionRequested = false
            outgoingEndedAtMs = 0L
            crossfadeTriggered.set(false)
            return
        }
        crossfadeJob?.cancel()
        crossfadeJob = null
        currentPlayerFilter?.enabled = false
        secondaryPlayerFilter?.enabled = false
        currentPlayerEqualizer?.apply {
            enabled = com.music.spotui.data.preferences.isEqualizerEnabled(appCtx ?: return)
            setBandGains(com.music.spotui.data.preferences.getEqualizerBandGains(appCtx ?: return))
        }
        secondaryPlayerEqualizer?.enabled = false
        val normCtx = appCtx
        if (normCtx != null) {
            val normMode = com.music.spotui.data.preferences.getAudioNormalizationMode(normCtx)
            currentPlayerNormalizer?.apply {
                enabled = normMode != com.music.spotui.data.preferences.NormalizationMode.OFF
                mode = normMode
            }
        } else {
            currentPlayerNormalizer?.enabled = com.music.spotui.data.preferences.isAudioNormalizationEnabled(appCtx ?: return)
        }
        secondaryPlayerNormalizer?.enabled = false
        runCatching { secondaryPlayer?.release() }
        secondaryPlayer = null
        secondaryPlayerFilter = null
        secondaryPlayerEqualizer = null
        secondaryPlayerNormalizer = null
        player?.volume = if (focusDucked) 0.2f else 1f
        isCrossfading = false
        pendingCrossfadeSong = null
        pendingCrossfadeIndex = -1
        promotionRequested = false
        outgoingEndedAtMs = 0L
        crossfadeTriggered.set(false)
        releaseWakeLock("spotui:crossfade")
    }

    private data class MusicReserve(val key: String, val safeUntil: Long, val duration: Long)
    @Volatile private var musicReserve: MusicReserve? = null

    private data class WatchPosition(
        val isPlaying: Boolean, val playWhenReady: Boolean, val duration: Long,
        val position: Long, val playbackState: Int, val generation: Long,
    )

    private var posSaveTick = 0
    @Volatile private var lastAutoAdvanceMs = 0L
    @Volatile private var lastCrossfadeCompletedMs = 0L
    @Volatile private var lastCrossfadedSongId = -1
    @Volatile private var lastEndPrefetchKey = ""

    private var videoMetadataWarmupJob: Job? = null
    private var videoMetadataWarmupId: String? = null

    private fun warmPodcastVideoOptionsOnWifi(context: Context, song: String) {
        if (!song.startsWith("yt_ep:") || currentSource == "Downloaded") return
        val videoId = song.removePrefix("yt_ep:").substringBefore('|')
        if (!videoId.matches(Regex("[A-Za-z0-9_-]{11}"))) return
        if (videoMetadataWarmupId == videoId && videoMetadataWarmupJob?.isActive == true) return
        videoMetadataWarmupJob?.cancel()
        videoMetadataWarmupId = videoId
        videoMetadataWarmupJob = scope.launch(Dispatchers.Main) {
            com.music.spotui.ui.screens.PodcastVideoSession.prewarm(context, videoId)
        }
    }

    private fun startPositionWatch() {
        appCtx?.let { ctx ->
            loadedQuery?.let { query -> warmPodcastVideoOptionsOnWifi(ctx, query) }
        }
        positionWatchJob?.cancel()
        positionWatchJob = scope.launch {
            val stallGuard = com.music.spotui.audio.BufferStallGuard()
            while (isActive) {
                kotlinx.coroutines.delay(1000)
                val ctx = appCtx ?: continue
                val playerSnapshot = withContext(Dispatchers.Main) {
                    if (webPlaybackActive()) ListeningRecorder.sample(ctx, SpotifyWebPlayer.isPlaying, SpotifyWebPlayer.durationMs)
                    else ListeningRecorder.sample(ctx, !playbackResolving && player?.isPlaying == true, player?.duration ?: 0L)
                    player?.let {
                        val reserveMs = it.bufferedPosition - it.currentPosition
                        musicReserve = if (it.isPlaying && !isCrossfading && !playbackResolving &&
                            reserveMs >= 10_000L && it.duration > it.bufferedPosition) {
                            val validFor = (reserveMs - 10_000L).coerceAtMost(1_500L)
                            remoteMusicKey(it)?.let { key ->
                                MusicReserve(key, SystemClock.elapsedRealtime() + validFor, cachedDurationMs)
                            }
                        } else null
                        val bufferingMusic = it.playbackState == ExoPlayer.STATE_BUFFERING &&
                            it.playWhenReady && playWhenResolved && !playbackResolving && !isCrossfading &&
                            loadedQuery == currentRequest && remoteMusicKey(it) != null &&
                            !webPlaybackActive() && com.music.spotui.sync.CloudPlayback.remotePlaying() == null
                        if (stallGuard.shouldRestart(SystemClock.elapsedRealtime(), bufferingMusic,
                                it.currentPosition, it.bufferedPosition)) {
                            val position = it.currentPosition.coerceAtLeast(0L)
                            it.currentMediaItem?.let { item ->
                                recordAudioIncident("Sin avance de audio durante 8 s. Reanudando en " + position + " ms")
                                cancelCurrentFill()
                                it.setMediaItem(item, position)
                                it.prepare()
                            }
                        }
                        // Recheck during transfers too: the queue can outlive a change of network.
                        if (it.playWhenReady && queueWriters.isNotEmpty() &&
                            com.music.spotui.audio.PlaybackLoadingPolicy.lowReserve(
                                it.currentPosition, it.bufferedPosition, it.duration
                            )) queueWriters.forEach { it() }
                        WatchPosition(it.isPlaying, it.playWhenReady, it.duration, it.currentPosition, it.playbackState, playbackGeneration.get())
                    }
                }
                if (playerSnapshot != null && playerSnapshot.generation == playbackGeneration.get()) {
                    cachedDurationMs = playerSnapshot.duration
                    cachedPositionMs = playerSnapshot.position
                    if (!playbackResolving && !webPlaybackActive() && loadedQuery == currentRequest &&
                        playerSnapshot.isPlaying && playerSnapshot.position > 0L) {
                        stablePositionQuery = loadedQuery
                        stablePositionMs = playerSnapshot.position
                    }
                    if (++posSaveTick % 5 == 0 && playerSnapshot.isPlaying && !webPlaybackActive()) {
                        if (cachedPositionMs > 0) com.music.spotui.data.preferences.saveLastPosition(ctx, cachedPositionMs)
                    }
                }
                if(com.music.spotui.sync.CloudPlayback.remotePlaying()!=null)continue
                // Record podcast progress from the playback engine every second. This also
                // works when the screen is closed, the player is paused or video is shown.
                // Web playback has its own clock; never use ExoPlayer's stale position then.
                boundState?.let { state ->
                    val url = state.songUrl.value
                    if (com.music.spotui.data.preferences.PodcastResumeStore.isEpisode(url)
                        && loadedQuery == url && !playbackResolving) {
                        // Never write the outgoing ExoPlayer's position as the newly
                        // selected episode's progress during a stream transition.
                        val episode = state.queue.value.firstOrNull { it.url == url }
                        if (episode != null) {
                            val web = url.startsWith("episode:") && webPlaybackActive()
                            val position = if (web) SpotifyWebPlayer.positionMs else playerSnapshot?.position ?: 0L
                            val duration = if (web) SpotifyWebPlayer.durationMs else playerSnapshot?.duration ?: 0L
                            com.music.spotui.data.preferences.PodcastResumeStore.record(
                                ctx, episode, position, duration, if (web) SpotifyWebPlayer.isPlaying else playerSnapshot?.isPlaying == true
                            )
                        }
                    }
                }
                if (isCrossfading) {
                    withContext(Dispatchers.Main) {
                        if (player?.playbackState == ExoPlayer.STATE_ENDED ||
                            player?.playbackState == ExoPlayer.STATE_IDLE) {
                            if (!promoteReadyCrossfadeOnEnd()) {
                                val nowMs = SystemClock.elapsedRealtime()
                                if (outgoingEndedAtMs == 0L) outgoingEndedAtMs = nowMs
                                // If incoming never recovers from buffering, do not
                                // leave the queue indefinitely parked on the ended player.
                                if (nowMs - outgoingEndedAtMs >= 10_000L) {
                                    Log.w(TAG, "Crossfade watchdog: incoming stalled after outgoing ended")
                                    val expected = pendingCrossfadeSong?.url
                                    cancelCrossfade()
                                    if (expected != null) advanceAfterCrossfadeFailure(ctx, expected)
                                }
                            }
                        } else {
                            outgoingEndedAtMs = 0L
                        }
                    }
                    continue
                }
                if (playbackResolving) continue
                val state = boundState ?: continue
                val watch = playerSnapshot ?: continue
                if (watch.generation != playbackGeneration.get() || !handlesCurrentPlayerOutcome(state.songUrl.value) ||
                    !wantsCurrentAudio() || webPlaybackActive()) continue
                val playing = watch.isPlaying || watch.playWhenReady
                val ended = watch.playbackState == ExoPlayer.STATE_ENDED
                val exoDur = watch.duration
                val pos = watch.position
                if (!playing && !ended) continue
                val preloadNow=android.os.SystemClock.elapsedRealtime()
                if(playing && preloadNow-lastQueuePreloadAt>30_000 && isNetworkAvailable(ctx)) {
                    lastQueuePreloadAt=preloadNow
                    refreshQueuePreload(ctx)
                }
                // Populate a one-item podcast queue as soon as playback is READY,
                // including hours-long episodes where duration is unavailable.
                // The request runs asynchronously; it never blocks the player.
                if (playing &&
                    com.music.spotui.data.preferences.PodcastResumeStore.isEpisode(state.songUrl.value) &&
                    state.queue.value.lastOrNull()?.url == state.songUrl.value &&
                    state.repeat.value == RepeatMode.OFF) {
                    scheduleAutofill(ctx)
                }
                if (exoDur == androidx.media3.common.C.TIME_UNSET && !ended) continue

                val currentSongUrl = state.songUrl.value
                val expectedMs = expectedDurationMs(currentSongUrl)
                val dur = when {
                    expectedMs != null && expectedMs > 0L -> {
                        if (exoDur > 0L && abs(exoDur - expectedMs) <= maxOf(15_000L, expectedMs / 10)) {
                            exoDur
                        } else {
                            expectedMs
                        }
                    }
                    exoDur > 0L -> exoDur
                    else -> 0L
                }
                if (dur <= 0L || pos < 0L) continue

                val crossfadeMs = com.music.spotui.data.preferences.getCrossfadeMs(ctx)
                val now = System.currentTimeMillis()

                val q = state.queue.value
                if (q.isEmpty()) continue
                val curSongId = state.songId.value
                val cur = state.currentQueueIndex().coerceIn(0, q.size - 1)

                // Trigger background-only queue radio when playing the final item.
                // Long podcasts get a head start; never block the playback loop.
                if (cur == q.lastIndex && q.isNotEmpty() &&
                    state.repeat.value == RepeatMode.OFF && pos > 3_000L &&
                    (dur - pos < (if (com.music.spotui.data.preferences.PodcastResumeStore.isEpisode(currentSongUrl))
                        120_000L else 45_000L))) {
                    scheduleAutofill(ctx)
                }

                // Low-impact next-track warmup. Unlike four parallel speculative
                // resolvers, one queued song at a time cannot starve the active podcast.
                if (cur >= 0 && cur < q.size - 1 && pos in 2_000L..8_000L &&
                    !com.music.spotui.data.preferences.PodcastResumeStore.isEpisode(q[cur + 1].url)) {
                    val nextUrl = q[cur + 1].url
                    if (lastStartPrefetchKey != nextUrl) {
                        lastStartPrefetchKey = nextUrl
                        scope.launch { delay(1_500L); if (!playbackResolving) refreshQueuePreload(ctx) }
                    }
                }

                // 1. Early Stream Pre-Resolution for upcoming track
                if (cur >= 0 && cur < q.size - 1) {
                    val nextSong = q[cur + 1]
                    val prefetchTriggerMs = maxOf(30_000L, crossfadeMs.toLong() + 15_000L)
                    val key = "$curSongId:${nextSong.url}"
                    if (pos >= dur - prefetchTriggerMs && key != lastEndPrefetchKey) {
                        lastEndPrefetchKey = key
                        refreshQueuePreload(ctx)
                        // A refresh alone reuses a sleeping job. Wake it now, without
                        // cancelling a healthy transfer or duplicating the lookup.
                        if (isNetworkAvailable(ctx) && nextSong.url == prefetchTargets.firstOrNull())
                            prefetchInFlight[nextSong.url]?.expedite()
                    }
                }

                // 2. Crossfade Trigger
                if (!ended && crossfadeMs > 0 && state.repeat.value != RepeatMode.ONE) {
                    if (lastCrossfadedSongId != curSongId && cur >= 0 && cur < q.size - 1) {
                        if (pos >= dur - crossfadeMs && pos >= dur / 2 && pos >= 5_000L && dur >= crossfadeMs + 3_000L) {
                            lastCrossfadedSongId = curSongId
                            withContext(Dispatchers.Main) {
                                if (watch.generation == playbackGeneration.get() &&
                                    handlesCurrentPlayerOutcome(currentSongUrl)) triggerCrossfade(ctx, crossfadeMs)
                            }
                            continue
                        }
                    }
                }

                // 3. Watchdog is a last resort: do NOT jump ahead 400ms early.
                // MediaSession Player.Listener handles STATE_ENDED; only help if an
                // ended state is still observed after the normal callback window.
                if (ended && !isCrossfading && now - lastAutoAdvanceMs >= 3000L) {
                    withContext(Dispatchers.Main) {
                        if (isCrossfading || !confirmedEnd(watch.generation)) return@withContext
                        lastAutoAdvanceMs = now
                        when (state.repeat.value) {
                            RepeatMode.ONE -> {
                                repeatListeningSession()
                                player?.seekTo(0)
                                player?.play()
                            }
                            RepeatMode.ALL -> next(ctx)
                            RepeatMode.OFF -> if (state.currentQueueIndex() in 0 until state.queue.value.lastIndex) next(ctx)
                        }
                    }
                }
            }
        }
    }

    fun cancelCrossfadeFromService() {
        cancelCrossfade()
    }

    fun getSecondaryPlayerForService(): ExoPlayer? = secondaryPlayer

    /**
     * Promotes a READY crossfade player if the outgoing track has ended before
     * the fade coroutine has published the swap. This closes the gap in which
     * old ExoPlayer ends, its STATE_ENDED is ignored, and the secondary is audible
     * but the session still points at the ended player.
     * Call only on the player's main looper.
     */
    fun promoteReadyCrossfadeOnEnd(): Boolean {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            onPlayerThread { promoteReadyCrossfadeOnEnd() }
            return true
        }
        if (!isCrossfading) return false
        val outgoing = player ?: return false
        if (outgoing.playbackState != ExoPlayer.STATE_ENDED &&
            outgoing.playbackState != ExoPlayer.STATE_IDLE) return false
        val incoming = secondaryPlayer ?: return false
        val song = pendingCrossfadeSong ?: return false
        val index = pendingCrossfadeIndex.takeIf { it >= 0 } ?: return false
        if (incoming.playbackState != ExoPlayer.STATE_READY) return false
        if (promotionRequested) return true
        promotionRequested = true
        Log.w(TAG, "Outgoing track ended during crossfade: promoting ready incoming track immediately")
        crossfadeJob?.cancel()
        // Do not use the IO scope to marshal the most time-sensitive transition.
        // A main-queue turn avoids reentrancy into MediaSession's Player.Listener,
        // but is not delayed by IO work or an IO thread being throttled.
        mainHandler.post {
            if (promotionRequested && isCrossfading && secondaryPlayer === incoming && pendingCrossfadeSong?.url == song.url) {
                // READY can be lost between the listener and this posted callback.
                // Let the watchdog retry once the same decoder has buffered again.
                promotionRequested = false
                if (incoming.playbackState == ExoPlayer.STATE_READY) {
                    scope.launch(Dispatchers.Main.immediate) { finalizeCrossfade(song, index) }
                }
            }
        }
        return true
    }

    private fun triggerCrossfade(ctx: Context, configuredMs: Int) {
        Log.i("SpotidroidTransition", "crossfade trigger requested, ms=$configuredMs " +
            "oldState=${player?.playbackState}, oldPlaying=${player?.isPlaying}, " +
            "oldPlayWhenReady=${player?.playWhenReady}")
        if (!playWhenResolved || pausedForTransientFocusLoss) return
        if (isCrossfading || !crossfadeTriggered.compareAndSet(false, true)) return
        fadingOut?.let { finishOutgoing(it) }
        val state = boundState ?: run { crossfadeTriggered.set(false); return }
        val q = state.queue.value
        if (q.isEmpty()) { crossfadeTriggered.set(false); return }
        val cur = state.currentQueueIndex().coerceIn(0, q.size - 1)
        if (cur < 0 || cur >= q.size - 1) { crossfadeTriggered.set(false); return }
        val nextSong = q[cur + 1]
        pendingCrossfadeSong = nextSong
        pendingCrossfadeIndex = cur + 1
        promotionRequested = false
        outgoingEndedAtMs = 0L
        isCrossfading = true
        publishPlaybackIntent()
        acquireWakeLock(ctx, "spotui:crossfade", 60_000L)
        val preparation = scope.launch {
            try {
                val readyAudio = cachedQueueAudio(nextSong.url, ctx)
                val nextUrl = readyAudio?.url ?: resolveStreamUrl(nextSong.url, ctx, forPlayback = false, queueLookup = true) ?: run {
                    withContext(Dispatchers.Main) {
                        cancelCrossfade(cancelPreparation = false)
                        advanceAfterCrossfadeFailure(ctx, nextSong.url)
                    }
                    return@launch
                }

                val djMode = com.music.spotui.data.preferences.isCrossfadeDjMode(ctx)
                val readyDeferred = kotlinx.coroutines.CompletableDeferred<Boolean>()

                val comp = withContext(Dispatchers.Main) {
                    val playerComp = createPlayerWithFilter(ctx, handleBecomingNoisy = false)
                    secondaryPlayer = playerComp.player
                    secondaryPlayerFilter = playerComp.filter
                    secondaryPlayerEqualizer = playerComp.equalizer
                    secondaryPlayerNormalizer = playerComp.normalizer

                    playerComp.player.addListener(object : androidx.media3.common.Player.Listener {
                        override fun onPlaybackStateChanged(playbackState: Int) {
                            if (playbackState == androidx.media3.common.Player.STATE_READY) {
                                Log.i("SpotidroidTransition", "incoming READY, starting fade when possible")
                                readyDeferred.complete(true)
                            } else if (playbackState == androidx.media3.common.Player.STATE_ENDED) {
                                readyDeferred.complete(false)
                            }
                        }

                        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                            Log.i("SpotidroidTransition", "incoming playWhenReady=$playWhenReady reason=$reason")
                        }

                        override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
                            Log.w("SpotidroidTransition", "incoming suppression=$playbackSuppressionReason")
                        }

                        override fun onIsPlayingChanged(isPlaying: Boolean) {
                            Log.i("SpotidroidTransition", "incoming isPlaying=$isPlaying")
                        }

                        override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                            Log.e(TAG, "Secondary player error during crossfade: ${error.message}", error)
                            // The preparation coroutine owns fallback exactly once.
                            readyDeferred.complete(false)
                        }
                    })

                    val metadataBuilder = androidx.media3.common.MediaMetadata.Builder()
                        .setTitle(nextSong.title)
                        .setArtist(nextSong.singer)
                    com.music.spotui.util.ArtworkHelper.attachArtwork(
                        metadataBuilder, ctx, nextSong.coverUri, "song/${nextSong.id}", nextUrl
                    )
                    val stableKey = readyAudio?.key ?: com.music.spotui.audio.LosslessCacheKeyFactory.buildCacheKey(
                        nextSong.spotifyTrackId.ifBlank { null }, nextUrl
                    )
                    if (nextUrl.startsWith("http")) temporaryAudio.register(nextSong.url, stableKey)
                    val item = MediaItem.Builder()
                        .setMediaId("song/${nextSong.id}")
                        .setUri(nextUrl)
                        .setCustomCacheKey(stableKey)
                        .apply { streamMimeType(nextUrl)?.let { setMimeType(it) } }
                        .setMediaMetadata(metadataBuilder.build())
                        .build()
                    prepareNormalization(playerComp.normalizer, nextSong.url, nextUrl)
                    playerComp.player.setMediaItem(item)
                    playerComp.player.prepare()
                    playerComp.player.volume = 0f
                    playerComp.player.playWhenReady = playWhenResolved && !pausedForTransientFocusLoss
                    playerComp
                }

                // Wait up to 6 seconds for secondary player to reach STATE_READY
                val isReady = withTimeoutOrNull(6000L) {
                    val alreadyReady = withContext(Dispatchers.Main) {
                        comp.player.playbackState == androidx.media3.common.Player.STATE_READY
                    }
                    if (alreadyReady) true else readyDeferred.await()
                } ?: false

                if (!isReady || !isActive) {
                    Log.w(TAG, "Crossfade preparation failed or timed out; normal transition fallback")
                    withContext(Dispatchers.Main) {
                        cancelCrossfade(cancelPreparation = false)
                        advanceAfterCrossfadeFailure(ctx, nextSong.url)
                    }
                    return@launch
                }

                val (remainingMs, isOldPlaying, oldEnded) = withContext(Dispatchers.Main) {
                    val p = player
                    if (p != null) {
                        val d = p.duration
                        val ps = p.currentPosition
                        val rem = if (d > 0 && ps >= 0) (d - ps) else configuredMs.toLong()
                        Triple(rem, p.isPlaying, p.playbackState == androidx.media3.common.Player.STATE_ENDED)
                    } else {
                        Triple(configuredMs.toLong(), false, true)
                    }
                }

                if (remainingMs <= 200L || !isOldPlaying || oldEnded) {
                    Log.d(TAG, "Old track already finished/ending (remainingMs=$remainingMs); finalizing crossfade immediately")
                    finalizeCrossfade(nextSong, cur + 1)
                    return@launch
                }

                val effectiveMs = minOf(configuredMs.toLong(), remainingMs).coerceAtLeast(500L).toInt()
                performCrossfade(effectiveMs, djMode, nextSong, cur + 1, comp.player)
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Manual next/pause/seek canceled the transition: never resurrect it.
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "crossfade failed", e)
                withContext(Dispatchers.Main) {
                    cancelCrossfade(cancelPreparation = false)
                    advanceAfterCrossfadeFailure(ctx, nextSong.url)
                }
            }
        }
        crossfadePreparationJob = preparation
    }

    /** During a failure keep the old track if still audible; otherwise advance.
     * A subsequent STATE_ENDED from the service handles tracks that were still playing.
     */
    private fun advanceAfterCrossfadeFailure(ctx: Context, expectedNextUrl: String) {
        val state = boundState ?: return
        val queue = state.queue.value
        val currentIndex = state.currentQueueIndex()
        if (currentIndex < 0 || queue.getOrNull(currentIndex + 1)?.url != expectedNextUrl) return
        val active = player ?: return
        val remaining = if (active.duration > 0L) active.duration - active.currentPosition else Long.MAX_VALUE
        if (!wantsCurrentAudio() || !handlesCurrentPlayerOutcome(state.songUrl.value)) return
        if (active.playbackState == ExoPlayer.STATE_ENDED && confirmedEnd() ||
            active.playbackState == ExoPlayer.STATE_IDLE && active.playerError != null ||
            active.playbackState == ExoPlayer.STATE_READY && remaining <= 500L) {
            lastAdvanceTimestamp = 0L
            next(ctx)
        }
    }

    private suspend fun performCrossfade(
        effectiveMs: Int,
        djMode: Boolean,
        nextSong: com.music.spotui.data.entity.SongsModel,
        nextIdx: Int,
        incoming: ExoPlayer,
    ) = withContext(Dispatchers.Main.immediate) {
        if (!isCrossfading || secondaryPlayer !== incoming) return@withContext
        val outgoing = player ?: return@withContext
        val outgoingFilter = currentPlayerFilter
        val incomingFilter = secondaryPlayerFilter
        val handoff = CrossfadeHandoff()
        // Advance using a monotonic clock instead of assuming every delay() fires
        // on schedule; Doze/GC/CPU pressure can stall coroutines between frames.
        val fadeDurationMs = effectiveMs.coerceAtLeast(150)
        val naturalNormalization = appCtx?.let {
            com.music.spotui.data.preferences.getAudioNormalizationMode(it) ==
                com.music.spotui.data.preferences.NormalizationMode.YOUTUBE_METADATA
        } == true
        if (djMode) {
            currentPlayerFilter?.apply {
                filterType = com.music.spotui.audio.BiquadFilter.FilterType.LOW_PASS
                cutoffFrequencyHz = CF_LPF_START_HZ; enabled = true
            }
            secondaryPlayerFilter?.apply {
                filterType = com.music.spotui.audio.BiquadFilter.FilterType.HIGH_PASS
                cutoffFrequencyHz = CF_HPF_START_HZ; enabled = true
            }
        }
        crossfadeJob?.cancel()
        ListeningRecorder.beginIncoming(nextSong)
        val job = scope.launch(Dispatchers.Main, start = CoroutineStart.LAZY) {
            try {
                val started = SystemClock.elapsedRealtime()
                while (isActive) {
                    if (handoff.promoted) {
                        if (fadingOut !== outgoing || player !== incoming) return@launch
                        if (!incoming.playWhenReady || outgoing.playbackState == ExoPlayer.STATE_ENDED) break
                    } else if (secondaryPlayer !== incoming || player !== outgoing || promotionRequested) return@launch
                    val elapsed = (SystemClock.elapsedRealtime() - started).coerceAtLeast(0L)
                    val progress = (elapsed.toFloat() / fadeDurationMs).coerceIn(0f, 1f)
                    val focusMultiplier = if (focusDucked) 0.2f else 1f
                    val (outGain, inGain) = com.music.spotui.audio.YouTubeVolume.crossfadeGains(progress, naturalNormalization)
                    outgoing.volume = outGain * focusMultiplier
                    incoming.volume = inGain * focusMultiplier
                    if (djMode) {
                        val fp = sigmoid(progress)
                        outgoingFilter?.cutoffFrequencyHz = expInterpolate(CF_LPF_START_HZ, CF_LPF_END_HZ, fp)
                        incomingFilter?.cutoffFrequencyHz = expInterpolate(CF_HPF_START_HZ, CF_HPF_END_HZ, fp)
                    }
                    if (!handoff.promoted) {
                        appCtx?.let { ListeningRecorder.sampleIncoming(it,
                            incoming.isPlaying && incoming.volume > 0f, incoming.duration) }
                        if (handoff.claim(incoming.isPlaying, incoming.volume, wantsCurrentAudio())) {
                            // Keep the same two decoders and the original fade clock.
                            finalizeCrossfade(nextSong, nextIdx, keepOutgoing = true)
                        }
                    }
                    if (progress >= 1f) break
                    delay(25L)
                }
                if (!handoff.promoted && secondaryPlayer === incoming) finalizeCrossfade(nextSong, nextIdx)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.e(TAG, "Crossfade envelope failed", failure)
                // Never reselect an already promoted song, or cancel a newer transition.
                if (secondaryPlayer === incoming) {
                    if (incoming.playbackState == ExoPlayer.STATE_READY) finalizeCrossfade(nextSong, nextIdx)
                    else {
                        cancelCrossfade(cancelPreparation = false)
                        appCtx?.let { advanceAfterCrossfadeFailure(it, nextSong.url) }
                    }
                }
            } finally {
                finishOutgoing(outgoing)
            }
        }
        crossfadeJob = job
        job.start()
        if (withTimeoutOrNull((effectiveMs + 8000).toLong()) { job.join() } == null) {
            job.cancel()
            finishOutgoing(outgoing)
            if (secondaryPlayer === incoming) finalizeCrossfade(nextSong, nextIdx)
        }
    }

    private suspend fun finalizeCrossfade(
        nextSong: com.music.spotui.data.entity.SongsModel,
        nextIdx: Int,
        keepOutgoing: Boolean = false,
    ) {
        withContext(Dispatchers.Main.immediate) {
            if (!isCrossfading || pendingCrossfadeSong?.url != nextSong.url ||
                pendingCrossfadeIndex != nextIdx) return@withContext
            val incoming = secondaryPlayer ?: return@withContext
            if (incoming.playbackState != ExoPlayer.STATE_READY) return@withContext
            val old = player
            Log.i("SpotidroidTransition", "finalize begin: outgoing=${old?.playbackState} " +
                "outgoingWhenReady=${old?.playWhenReady}; incoming=${incoming.playbackState} " +
                "incomingWhenReady=${incoming.playWhenReady}; " +
                "incomingSuppression=${incoming.playbackSuppressionReason}")

            // A single session-owned AudioFocusRequest remains held throughout
            // the transition. Neither ExoPlayer acquires/abandons it on release.
            old?.setHandleAudioBecomingNoisy(false)
            incoming.setHandleAudioBecomingNoisy(true)
            if (!keepOutgoing) {
                incoming.volume = if (focusDucked) 0.2f else 1f
                currentPlayerFilter?.enabled = false
                currentPlayerEqualizer?.enabled = false
                currentPlayerNormalizer?.enabled = false
                secondaryPlayerFilter?.enabled = false
            }
            val ctx = appCtx
            if (ctx != null) {
                secondaryPlayerEqualizer?.apply {
                    enabled = com.music.spotui.data.preferences.isEqualizerEnabled(ctx)
                    setBandGains(com.music.spotui.data.preferences.getEqualizerBandGains(ctx))
                }
                val normMode = com.music.spotui.data.preferences.getAudioNormalizationMode(ctx)
                secondaryPlayerNormalizer?.apply {
                    enabled = normMode != com.music.spotui.data.preferences.NormalizationMode.OFF
                    mode = normMode
                }
            }

            player = incoming
            if (keepOutgoing) fadingOut = old
            playbackGeneration.incrementAndGet()
            playbackResolving = false
            retriedEarlyEnd = false
            currentRequest = nextSong.url
            loadedQuery = nextSong.url
            stablePositionQuery = nextSong.url
            stablePositionMs = incoming.currentPosition
            cachedPositionMs = incoming.currentPosition
            cachedDurationMs = incoming.duration
            currentPlayerFilter = secondaryPlayerFilter
            currentPlayerEqualizer = secondaryPlayerEqualizer
            currentPlayerNormalizer = secondaryPlayerNormalizer
            secondaryPlayer = null
            secondaryPlayerFilter = null
            secondaryPlayerEqualizer = null
            secondaryPlayerNormalizer = null

            metaTitle = nextSong.title
            metaArtist = nextSong.singer
            metaCover = nextSong.coverUri
            currentMediaId = "song/${nextSong.id}"
            appCtx?.let { ListeningRecorder.sample(it, old?.isPlaying == true, old?.duration ?: 0L) }
            ListeningRecorder.promoteIncoming(nextSong)
            boundState?.setSongUrl(nextSong.url)
            boundState?.updateSongState(
                nextSong.coverUri, nextSong.title, nextSong.singer, true,
                nextSong.id, nextIdx, nextSong.album,
            )

            // The incoming instance may have been muted/suppressed while the
            // outgoing one owned audio focus; resume the intended play state.
            if (playWhenResolved && !pausedForTransientFocusLoss) {
                incoming.playWhenReady = true
                if (!incoming.isPlaying) incoming.play()
            }

            onPlayerSwapped?.invoke(old, incoming)
            if (!keepOutgoing) runCatching {
                old?.pause()
                old?.stop()
                old?.release()
            }
            queueSearchRounds.remove(nextSong.url)
            temporaryAudio.playing(nextSong.url)
            pruneTemporaryAudio()
            cancelCurrentFill()
            if (incoming.isPlaying) fillCurrentMusic(incoming)
            val localDownload = appCtx?.let { ctx ->
                com.music.spotui.data.preferences.downloadedPathForQuery(ctx, nextSong.url, nextSong.id, nextSong.spotifyTrackId)
            }?.takeIf { path -> incoming.currentMediaItem?.localConfiguration?.uri == android.net.Uri.fromFile(java.io.File(path)) }
            currentSource = if (localDownload != null) "Downloaded" else sourceCache[nextSong.url] ?: currentSource
            currentQuality = if (localDownload != null) java.io.File(localDownload).extension.uppercase() else qualityCache[nextSong.url] ?: currentQuality
            if (incoming.isPlaying) recordPlayedDriveLink(nextSong.url, nextSong.title, nextSong.singer)
            playWhenResolved = true
            lastEndPrefetchKey = ""
            lastCrossfadeCompletedMs = SystemClock.elapsedRealtime()
            isCrossfading = false
            publishPlaybackIntent()
            pendingCrossfadeSong = null
            pendingCrossfadeIndex = -1
            promotionRequested = false
            outgoingEndedAtMs = 0L
            crossfadeTriggered.set(false)
            // ExoPlayer's WAKE_MODE_LOCAL now owns the continuous playback lock.
            releaseWakeLock("spotui:crossfade")
            com.music.spotui.sync.CloudPlayback.playbackChanged()
            Log.i("SpotidroidTransition", "finalize complete: newState=${incoming.playbackState} " +
                "newPlaying=${incoming.isPlaying} newWhenReady=${incoming.playWhenReady} " +
                "suppression=${incoming.playbackSuppressionReason}")
        }
        startPositionWatch()
    }

    @Volatile private var sleepJob: kotlinx.coroutines.Job? = null
    @Volatile var sleepTimerEndAt: Long = 0L
        private set

    fun setSleepTimer(durationMillis: Long) {
        if(com.music.spotui.sync.CloudPlayback.route("sleep",durationMillis))return
        sleepJob?.cancel()
        if (durationMillis <= 0L) {
            sleepTimerEndAt = 0L
            com.music.spotui.sync.CloudPlayback.playbackChanged()
            return
        }
        sleepTimerEndAt = System.currentTimeMillis() + durationMillis
        com.music.spotui.sync.CloudPlayback.playbackChanged()
        sleepJob = scope.launch {
            kotlinx.coroutines.delay(durationMillis)
            withContext(Dispatchers.Main) { pause() }
            sleepTimerEndAt = 0L
        }
    }

    fun cancelSleepTimer() {
        if(com.music.spotui.sync.CloudPlayback.route("sleep",0))return
        com.music.spotui.sync.CloudPlayback.playbackChanged()
        sleepJob?.cancel()
        sleepJob = null
        sleepTimerEndAt = 0L
    }
}
