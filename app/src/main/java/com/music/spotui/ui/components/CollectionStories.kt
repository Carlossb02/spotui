package com.music.spotui.ui.components

import android.content.Intent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ClippingMediaSource
import androidx.media3.exoplayer.source.FilteringMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import androidx.navigation.NavController
import com.bumptech.glide.integration.compose.ExperimentalGlideComposeApi
import com.bumptech.glide.integration.compose.GlideImage
import com.music.spotui.data.entity.SongsModel
import com.music.spotui.data.entity.PodcastModel
import com.music.spotui.data.preferences.SubscribedPodcastPref
import com.music.spotui.data.preferences.isArtistFollowed
import com.music.spotui.data.preferences.addFollowedArtist
import com.music.spotui.data.preferences.removeFollowedArtist
import com.music.spotui.data.api.Api
import com.music.spotui.data.api.SpotifySync
import com.music.spotui.data.preferences.PodcastResumeStore
import com.music.spotui.di.SongPlayer
import com.music.spotui.ui.screens.PodcastVideoStreams
import com.music.spotui.ui.screens.CanvasVideo
import com.music.spotui.util.ExpiringLruCache
import com.music.spotui.util.SharedWork
import com.music.spotui.util.uiLocalized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.ensureActive

@OptIn(ExperimentalGlideComposeApi::class)
@Composable
internal fun CollectionStoriesButton(cover: String, enabled: Boolean, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(44.dp)
        .semantics { contentDescription = "Historias" }) {
        Box(Modifier.size(29.dp, 38.dp), contentAlignment = Alignment.Center) {
            Box(Modifier.offset(x = 4.dp, y = 2.dp).size(24.dp, 31.dp)
                .background(Color.White.copy(alpha = .25f), RoundedCornerShape(7.dp)))
            Box(Modifier.offset(x = (-2).dp).size(24.dp, 33.dp)
                .clip(RoundedCornerShape(7.dp)).background(Color(0xFF28303B))
                .border(1.3.dp, Color.White.copy(alpha = .8f), RoundedCornerShape(7.dp)),
                contentAlignment = Alignment.Center) {
                if (cover.isNotBlank()) {
                    GlideImage(cover, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .27f)))
                }
                if (cover.isBlank()) Icon(Icons.Default.GraphicEq, null, Modifier.size(15.dp), tint = Color.White)
            }
        }
    }
}

@OptIn(ExperimentalGlideComposeApi::class)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
internal fun CollectionStories(
    title: String, cover: String, songs: List<SongsModel>, accent: Color,
    navController: NavController, podcast: PodcastModel?, shuffleSeed: Int,
    resumeUrl: String?, resumePosition: Long, resumePaused: Boolean, resumeMuted: Boolean,
    onVisitArtist: (String, Long, Boolean, Boolean) -> Unit, onDismiss: () -> Unit,
) {
    val clips by produceState<List<SongsModel>?>(null, songs) {
        if (value.isNullOrEmpty()) value = withContext(Dispatchers.Default) { collectionStoryItems(songs, kotlin.random.Random(shuffleSeed)) }
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(
        usePlatformDefaultWidth = false, decorFitsSystemWindows = false,
    )) {
        Box(Modifier.fillMaxSize().background(Color(0xFF101014)), contentAlignment = Alignment.Center) {
            val available = clips
            if (available.isNullOrEmpty()) {
                Column(Modifier.safeDrawingPadding().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    if (available == null) CircularProgressIndicator() else Text("No hay fragmentos disponibles.", color = Color.White)
                    TextButton(onClick = onDismiss) { Text("Cerrar") }
                }
            } else {
                CollectionStoryPager(title, cover, available, songs, accent, navController, podcast,
                    resumeUrl, resumePosition, resumePaused, resumeMuted, onVisitArtist, onDismiss)
            }
        }
    }
}

@OptIn(ExperimentalGlideComposeApi::class)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
private fun CollectionStoryPager(
    title: String, cover: String, clips: List<SongsModel>, songs: List<SongsModel>,
    accent: Color, navController: NavController, podcast: PodcastModel?,
    resumeUrl: String?, resumePosition: Long, resumePaused: Boolean, resumeMuted: Boolean,
    onVisitArtist: (String, Long, Boolean, Boolean) -> Unit, onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val pages = if (clips.size > 1) Int.MAX_VALUE else 1
    val restoredIndex = clips.indexOfFirst { it.url == resumeUrl }
    val initialPage = (pages / 2 / clips.size) * clips.size + restoredIndex.coerceAtLeast(0)
    val pager = rememberPagerState(initialPage = initialPage) { pages }
    var pendingPosition by remember { mutableLongStateOf(if (restoredIndex >= 0) resumePosition else 0L) }
    val audioCache = remember { ExpiringLruCache<String, String>(8, 4 * 60_000L) }
    val videoCache = remember { ExpiringLruCache<String, String>(8, 4 * 60_000L) }
    val lookupScope = rememberCoroutineScope()
    val videoLookups = remember(lookupScope) { SharedWork<String, String?>(lookupScope) }
    // Only the visible player owns audio focus. The other holds the next clipped source.
    val page = pager.settledPage
    val slots = remember { Array(2) { StorySlot() } }
    val players = remember { List(2) {
        ExoPlayer.Builder(context).setLoadControl(
            DefaultLoadControl.Builder().setBufferDurationsMs(2_500, 12_000, 350, 700).build(),
        ).build().apply {
            setAudioAttributes(AudioAttributes.DEFAULT, true)
            setHandleAudioBecomingNoisy(true)
            repeatMode = Player.REPEAT_MODE_ONE
        }
    } }
    val player = players[page % 2]
    val slot = slots[page % 2]
    val lookups = remember { mutableMapOf<String, Deferred<String?>>() }
    val visuals = remember { mutableMapOf<String, kotlinx.coroutines.Job>() }
    var foreground by remember { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) }
    var muted by remember { mutableStateOf(restoredIndex >= 0 && resumeMuted) }
    var artistMenu by remember { mutableStateOf(false) }
    var paused by remember(pager.settledPage) { mutableStateOf(restoredIndex >= 0 && pager.settledPage == initialPage && resumePaused) }
    var resolvedPage by remember { mutableStateOf<Int?>(null) }
    var preparedPage by remember { mutableStateOf<Int?>(null) }
    var menu by remember { mutableStateOf<SongsModel?>(null) }
    var savedIn by remember { mutableStateOf<SongsModel?>(null) }
    val durationCache = remember { ExpiringLruCache<String, Long>(8, 4 * 60_000L) }
    val artistPhotos = remember { ExpiringLruCache<String, String>(100, 30 * 60_000L) }
    val canvasCache = remember { ExpiringLruCache<String, String>(12, 5 * 60_000L) }
    var canvas by remember { mutableStateOf<Pair<Int, String>?>(null) }
    var hasVideo by remember { mutableStateOf(false) }
    var audioFallback by remember { mutableStateOf<MediaSource?>(null) }
    var status by remember { mutableIntStateOf(Player.STATE_IDLE) }
    var playing by remember { mutableStateOf(false) }
    var failure by remember(page) { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(0f) }
    var restore by remember { mutableStateOf<(() -> Unit)?>(null) }
    var failedMedia by remember(page) { mutableStateOf(false) }
    var audioAttempt by remember(page) { mutableIntStateOf(0) }
    val active = clips[page % clips.size]
    val canPlayPreview = foreground && !pager.isScrollInProgress && !paused && menu == null && savedIn == null && !artistMenu
    val playPreview = preparedPage == page && canPlayPreview
    val latestCanPlayPreview by rememberUpdatedState(canPlayPreview)
    val latestDismiss by rememberUpdatedState(onDismiss)
    val followed = followedArtistIds()
    val followChoices = remember { mutableStateMapOf<String, Boolean>() }
    val artists = rememberSongArtists(active, podcast == null)
    fun openArtist(name: String, id: String) {
        artistMenu = false
        onVisitArtist(active.url, if (preparedPage == page) player.currentPosition else 0L, paused, muted)
        navController.navigate(com.music.spotui.ui.navigation.artistRoute(name, id))
    }

    val rejectedAudio = remember { ExpiringLruCache<String, String>(8, 4 * 60_000L) }
    var playingQuery by remember { mutableStateOf<String?>(null) }
    suspend fun audioFor(song: SongsModel, activePreview: Boolean = false): String? {
        val rejected = rejectedAudio.get(song.url)
        if (!activePreview || PodcastResumeStore.isEpisode(song.url) || com.music.spotui.data.preferences.useSongLinks(context))
            audioCache.get(song.url)?.takeUnless { it == rejected }?.let { return it }
        // A visible story must have time to complete metadata plus the ordered YouTube search.
        val budget = if (activePreview && !PodcastResumeStore.isEpisode(song.url)) STORY_LOOKUP_MS else 10_000L
        return resolveStoryContent(budget) {
            withContext(Dispatchers.IO) {
                SongPlayer.resolveCollectionStory(song, context.applicationContext, rejected, activePreview)
            }
        }?.also {
            rejectedAudio.remove(song.url)
            audioCache.put(song.url, it)
        }
    }

    fun episodeVideoId(song: SongsModel): String? = song.url.takeIf { it.startsWith("yt_ep:") }
        ?.removePrefix("yt_ep:")?.substringBefore('|')?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{11}")) }
    val currentEpisodeVideoId by rememberUpdatedState(episodeVideoId(active))

    suspend fun videoFor(videoId: String): String? = videoCache.get(videoId) ?: videoLookups.await(videoId) {
        resolveStoryContent(18_000L) {
            PodcastVideoStreams.resolveStoryPreview(videoId)
        }?.also { videoCache.put(videoId, it) }
    }

    fun trackId(song: SongsModel): String = SpotifySync.cleanTrackId(song.spotifyTrackId.ifBlank {
        song.url.substringBefore('|').takeIf { it.startsWith("spotify:track:") }.orEmpty()
    })
    suspend fun canvasFor(song: SongsModel): String? {
        val id = trackId(song)
        if (!id.matches(Regex("[A-Za-z0-9]{22}")) || PodcastResumeStore.isEpisode(song.url)) return null
        return canvasCache.get(id) ?: resolveStoryContent(9_000L) {
            withContext(Dispatchers.IO) {
                Api(context.applicationContext).getCanvasUrl(id)
                    ?: com.metrolist.spotify.Spotify.canvasUrl(id)
            }
        }?.also { canvasCache.put(id, it) }
    }
    suspend fun mediaFactory(video: Boolean = false) = withContext(Dispatchers.IO) {
        val music = !video && podcast == null
        if (music) StoryMediaCache.musicSource(context.applicationContext)
        else ProgressiveMediaSource.Factory(StoryMediaCache.factory(context.applicationContext, video))
    }

    fun restoreStoryAudio(): Boolean {
        val backup = audioFallback ?: return false
        val position = player.currentPosition.coerceIn(0L, STORY_DURATION_MS - 1L)
        audioFallback = null
        hasVideo = false
        currentEpisodeVideoId?.let { videoCache.remove(it) }
        player.setMediaSource(backup, position)
        player.prepare()
        return true
    }

    DisposableEffect(players) {
        onDispose {
            players.forEach { it.release() }
            restore?.invoke()
        }
    }
    DisposableEffect(player, lifecycle, page) {
        val events = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) { status = playbackState }
            override fun onIsPlayingChanged(isPlaying: Boolean) { playing = isPlaying }
            override fun onPlayerError(error: PlaybackException) {
                if (restoreStoryAudio()) return
                failedMedia = true
                val query = playingQuery
                if (query != null) audioCache.get(query)?.let { durationCache.remove(it) }
                if (query != null && error.isDeniedStoryAudio()) {
                    audioCache.get(query)?.let { rejectedAudio.put(query, it) }
                    audioCache.remove(query)
                }
                failure = true
            }
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> foreground = true
                Lifecycle.Event.ON_STOP -> { foreground = false; player.pause() }
                else -> Unit
            }
        }
        player.addListener(events)
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            player.removeListener(events)
            player.pause()
        }
    }
    LaunchedEffect(player, muted) { player.volume = if (muted) 0f else 1f }
    LaunchedEffect(page, preparedPage, playPreview) { player.playWhenReady = playPreview }
    LaunchedEffect(page, foreground) {
        canvas = if (foreground) canvasFor(active)?.let { page to it } else null
    }
    LaunchedEffect(page) { artistMenu = false }
    LaunchedEffect(page, failure, audioAttempt) {
        if (failure && audioAttempt < 2) {
            if (rejectedAudio.get(active.url) == null) delay(400)
            audioCache.remove(active.url)
            audioAttempt++
        }
    }
    LaunchedEffect(page, audioAttempt) {
        resolvedPage = null
        preparedPage = null
        player.playWhenReady = false
        val warm = slot.url == active.url && audioAttempt == 0 && player.playerError == null &&
            player.playbackState in listOf(Player.STATE_BUFFERING, Player.STATE_READY)
        slot.url = null
        if (!warm) {
            player.stop()
            player.clearMediaItems()
        }
        status = player.playbackState
        progress = 0f
        failure = false
        hasVideo = false
        audioFallback = null
        val song = active
        val videoId = episodeVideoId(song)
        playingQuery = song.url
        if (warm) {
            lookups.remove(song.url)
            audioFallback = slot.fallback
            hasVideo = audioFallback != null
            slot.fallback = null
            if (restore == null) restore = SongPlayer.pauseForCollectionStories()
            preparedPage = page
            player.playWhenReady = latestCanPlayPreview
        } else {
            val preview = videoId?.let { id -> async { videoFor(id) } }
            val pending = lookups.remove(song.url)?.takeUnless { it.isCancelled }
            val audio = pending?.let { resolveStoryContent(STORY_LOOKUP_MS) { it.await() } }
                ?: audioFor(song, activePreview = true)
            if (audio.isNullOrBlank()) {
                preview?.cancel()
                failure = true
                return@LaunchedEffect
            }
            resolvedPage = page
            val factory = mediaFactory()
            val videoFactory = videoId?.let { mediaFactory(video = true) }
            fun source(url: String) = factory.createMediaSource(MediaItem.fromUri(url))
            // Music can open directly at the clip, without preparing the full stream first.
            val opening = useOpeningClip(audioAttempt, podcast != null || PodcastResumeStore.isEpisode(song.url), failedMedia)
            val knownDuration = when {
                opening -> STORY_DURATION_MS
                videoId == null && audioAttempt == 0 -> song.durationMs.toLong().takeIf { it > 0 }
                else -> null
            }
            var seekable = !opening
            val actualDuration = durationCache.get(audio) ?: knownDuration ?: run {
                player.setMediaSource(source(audio))
                player.prepare()
                withTimeoutOrNull(6_000L) {
                    while (!failure && (player.duration <= 0 || !player.isCurrentMediaItemSeekable)) {
                        if (videoId == null && player.playbackState == Player.STATE_READY) break
                        delay(50)
                    }
                    seekable = player.isCurrentMediaItemSeekable
                    if (failure) null else storyDuration(player.duration, song.durationMs.toLong(), seekable, videoId != null)
                }?.also { if (seekable) durationCache.put(audio, it) }
            }
            if (actualDuration == null) {
                failedMedia = true
                preview?.cancel()
                player.stop()
                failure = true
                return@LaunchedEffect
            }
            val start = if (seekable) storyStartPosition(actualDuration) else 0L
            fun clip(media: MediaSource): MediaSource = ClippingMediaSource.Builder(media)
                .setStartPositionMs(start).setEndPositionMs(start + STORY_DURATION_MS).build()
            fun selectMedia(video: String?, position: Long) {
                val audioSource = source(audio)
                audioFallback = if (video != null) clip(source(audio)) else null
                hasVideo = video != null
                val media = if (video == null) audioSource else MergingMediaSource(
                    true, audioSource, FilteringMediaSource(
                        checkNotNull(videoFactory).createMediaSource(MediaItem.fromUri(video)), C.TRACK_TYPE_VIDEO,
                    ),
                )
                player.setMediaSource(clip(media), position)
                player.prepare()
                player.playWhenReady = latestCanPlayPreview
            }
            if (restore == null) restore = SongPlayer.pauseForCollectionStories()
            val target = if (page == initialPage) pendingPosition.coerceIn(
                0L, (minOf(actualDuration, STORY_DURATION_MS) - 1L).coerceAtLeast(0L)
            ) else 0L
            pendingPosition = 0L
            val readyVideo = if (preview?.isCompleted == true) preview.await() else null
            selectMedia(readyVideo, target)
            preparedPage = page
            if (readyVideo == null) {
                val lateVideo = preview?.await()
                if (lateVideo != null && !failure) {
                    val position = player.currentPosition.coerceIn(0L,
                        (minOf(actualDuration, STORY_DURATION_MS) - 1L).coerceAtLeast(0L))
                    selectMedia(lateVideo, position)
                }
            }
        }
        // Watch subsequent stalls too, including a stalled network read on a loop.
        while (!failure) {
            delay(500L)
            if (status != Player.STATE_BUFFERING || !latestCanPlayPreview) continue
            val stalled = withTimeoutOrNull(STORY_BUFFER_MS) {
                while (status == Player.STATE_BUFFERING && latestCanPlayPreview && !failure) delay(200L)
                false
            } ?: true
            if (stalled && !restoreStoryAudio()) {
                failedMedia = true
                player.stop()
                audioCache.get(song.url)?.let { durationCache.remove(it) }
                audioCache.remove(song.url)
                failure = true
            }
        }
    }
    val allowLookahead = (resolvedPage == page || preparedPage == page) && !failure
    LaunchedEffect(page, foreground, allowLookahead) {
        val upcoming = if (foreground && allowLookahead)
            storyLookahead(page, clips.size).map { clips[it] } else emptyList()
        // A swipe must not cancel an in-flight lookup just as the visible player joins it.
        val keep = upcoming.map { it.url } + if (foreground) listOf(active.url) else emptyList()
        for (key in lookups.keys.toList()) if (key !in keep) lookups.remove(key)?.cancel()
        for (key in visuals.keys.toList()) if (key !in keep) visuals.remove(key)?.cancel()
        val spare = players[1 - page % 2]
        val ahead = slots[1 - page % 2]
        ahead.url = null
        ahead.fallback = null
        spare.pause()
        spare.stop()
        spare.clearMediaItems()
        val next = upcoming.firstOrNull() ?: return@LaunchedEffect
        delay(180L) // Skip transient pages during rapid swipes.
        upcoming.forEach { song ->
            if (visuals[song.url]?.isActive != true) {
                visuals[song.url] = lookupScope.launch {
                    launch { canvasFor(song) }
                    launch { episodeVideoId(song)?.let { videoFor(it) } }
                }
            }
            if (lookups[song.url]?.isActive != true && audioCache.get(song.url) == null) {
                lookups[song.url] = lookupScope.async {
                    audioFor(song, activePreview = true)
                }
            }
        }
        // Never wait for Canvas or the podcast video before preparing music.
        // Leave failed speculative lookups for the visible page.
        val pending = lookups[next.url]
        val resolved = audioCache.get(next.url) ?: pending?.await()
        var url = resolved ?: return@LaunchedEffect
        suspend fun prepareAhead(url: String) {
            val factory = mediaFactory()
            fun source() = factory.createMediaSource(MediaItem.fromUri(url))
            val episode = PodcastResumeStore.isEpisode(next.url)
            val length = durationCache.get(url) ?: next.durationMs.toLong().takeIf { !episode && it > 0 } ?: run {
                spare.setMediaSource(source())
                spare.prepare()
                withTimeoutOrNull(6_000L) {
                    while (spare.duration <= 0 && spare.playerError == null) delay(50)
                    spare.duration.takeIf { it > 0 && spare.isCurrentMediaItemSeekable }
                }?.also { durationCache.put(url, it) } ?: run { spare.stop(); return }
            }
            val start = storyStartPosition(length)
            fun clipped(media: MediaSource) = ClippingMediaSource.Builder(media)
                .setStartPositionMs(start).setEndPositionMs(start + STORY_DURATION_MS).build()
            val id = episodeVideoId(next)
            val video = id?.let { videoFor(it) }
            val media = if (video != null) {
                val stream = mediaFactory(video = true).createMediaSource(MediaItem.fromUri(video))
                ahead.fallback = clipped(source())
                MergingMediaSource(true, source(), FilteringMediaSource(stream, C.TRACK_TYPE_VIDEO))
            } else source()
            spare.setMediaSource(clipped(media))
            spare.prepare()
            ahead.url = next.url
        }
        try {
            prepareAhead(url)
            // Spare players have no visible listener. Renew a rejected music URL
            // while this story is still playing instead of retrying it on swipe.
            if (podcast == null && ahead.url != null) {
                val error = withTimeoutOrNull(12_000L) {
                    while (spare.playerError == null && spare.playbackState != Player.STATE_READY) delay(80)
                    spare.playerError
                }
                if (error != null) {
                    lookups.remove(next.url)
                    ahead.url = null
                    spare.stop()
                    durationCache.remove(url)
                    audioCache.remove(next.url)
                    if (error.isDeniedStoryAudio()) rejectedAudio.put(next.url, url)
                    url = audioFor(next, activePreview = true) ?: return@LaunchedEffect
                    prepareAhead(url)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            spare.stop()
            android.util.Log.d("CollectionStories", "Could not preload next story", error)
        }
    }
    LaunchedEffect(page, foreground, playing) {
        while (playing && foreground) {
            progress = (player.currentPosition / (player.duration.takeIf { it > 0 } ?: STORY_DURATION_MS).toFloat())
                .coerceIn(0f, 1f)
            delay(150)
        }
    }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        VerticalPager(pager, modifier = Modifier.fillMaxSize()) { index ->
            val song = clips[index % clips.size]
            val selected = index == page
            val artwork = song.coverUri.ifBlank { cover }
            val video = canvas?.takeIf { selected && it.first == index }?.second
            var canvasFrame by remember(index, video) { mutableStateOf(false) }
            val showEpisodeVideo = selected && hasVideo && preparedPage == index
            var episodeFrame by remember(index, showEpisodeVideo) { mutableStateOf(false) }
            val shareLink = remember(song) { storyLink(song) }
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Box(Modifier.widthIn(max = 460.dp).fillMaxWidth().fillMaxHeight().clip(RoundedCornerShape(22.dp)).background(Color(0xFF191820))) {
                if (video != null) {
                    CanvasVideo(video, Modifier.fillMaxSize(), playing = playPreview, textureSurface = true,
                        onError = { if (canvas == (index to video)) canvas = null },
                        onFirstFrame = { canvasFrame = true },
                        onSurfaceDetached = { canvasFrame = false })
                }
                if (!canvasFrame) {
                    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(
                        accent, Color(0xFF292431), Color(0xFF15131B),
                    ))))
                }
                Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(
                    Color.Black.copy(alpha = .52f), Color.Transparent, Color.Black.copy(alpha = .86f),
                ))))
                Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 16.dp, vertical = 6.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = latestDismiss) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, "Cerrar historias", tint = Color.White)
                        }
                        Text(title, color = Color.White, fontWeight = FontWeight.SemiBold, maxLines = 1,
                            overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(horizontal = 6.dp))
                        IconButton(onClick = { paused = !paused }) {
                            Icon(if (paused) Icons.Default.PlayArrow else Icons.Default.Pause,
                                if (paused) "Reanudar fragmento" else "Pausar fragmento", tint = Color.White)
                        }
                        IconButton(onClick = { muted = !muted }) {
                            Icon(if (muted) Icons.Default.VolumeOff else Icons.Default.VolumeUp,
                                if (muted) "Activar sonido" else "Silenciar", tint = Color.White)
                        }
                    }
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        if (showEpisodeVideo) {
                            StoryVideo(player, Modifier.fillMaxWidth().aspectRatio(16f / 9f)) { episodeFrame = true }
                        }
                        if (!canvasFrame && !episodeFrame) {
                            GlideImage(artwork.takeIf(String::isNotBlank), null,
                                Modifier.fillMaxWidth(.82f).aspectRatio(1f).clip(RoundedCornerShape(19.dp))
                                    .background(Color(0xFF292431)),
                                contentScale = ContentScale.Crop)
                        }
                        if (selected && !failure && status != Player.STATE_READY && status != Player.STATE_ENDED) {
                            CircularProgressIndicator(Modifier.size(28.dp), color = Color.White, strokeWidth = 2.dp)
                        }
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        if (selected) StoryArtistPhotos(artists, podcast, artistPhotos, ::openArtist)
                        Text(song.singer.ifBlank { song.album }, color = Color.White, fontWeight = FontWeight.Medium,
                            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        if (selected) {
                            when {
                                podcast != null -> StoryPodcastFollowButton(podcast)
                                artists.size > 1 -> StoryActionButton(
                                    uiLocalized("See all"), StoryActionStyle.Browse,
                                ) { artistMenu = true }
                                artists.size == 1 -> StoryArtistFollowButton(artists.first(), followed, followChoices)
                            }
                        }
                        if (shareLink != null) IconButton(onClick = {
                            val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, shareLink)
                            context.startActivity(Intent.createChooser(intent, "Compartir"))
                        }) { Icon(Icons.Default.Share, "Compartir", tint = Color.White) }
                        IconButton(onClick = { menu = song }) { Icon(Icons.Default.MoreVert, "Más opciones", tint = Color.White) }
                    }
                    val saved = if (selected) rememberTrackSaved(song, false) else false
                    val label = if (PodcastResumeStore.isEpisode(song.url)) "Escuchar episodio" else "Escuchar canción"
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Color.White.copy(alpha = .14f))
                        .padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Row(Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).clickable(onClickLabel = label) {
                            restore = null
                            player.pause()
                            SongPlayer.playFromCollectionStory(context, songs, song, title)
                            latestDismiss()
                        }, verticalAlignment = Alignment.CenterVertically) {
                            GlideImage(artwork, null, Modifier.size(50.dp).clip(RoundedCornerShape(10.dp)),
                                contentScale = ContentScale.Crop)
                            Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                                Text(song.title, color = Color.White, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (song.explicit) {
                                        ExplicitBadge()
                                        Spacer(Modifier.width(6.dp))
                                    }
                                    Text(song.singer, color = Color.White.copy(alpha = .75f), maxLines = 1,
                                        overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                        LibrarySaveIcon(saved = saved) { savedIn = song }
                    }
                    Canvas(Modifier.fillMaxWidth().padding(horizontal = 4.dp).height(18.dp)) {
                        val y = center.y
                        drawLine(Color.White.copy(alpha = .23f), Offset(0f, y), Offset(size.width, y), 2.dp.toPx(), StrokeCap.Round)
                        if (selected && progress > 0f) drawLine(Color.White, Offset(0f, y),
                            Offset(size.width * progress, y), 2.dp.toPx(), StrokeCap.Round)
                    }
                }
            }
        }
    }
    }
    if (artistMenu) StoryArtistsSheet(artists, followed, followChoices, artistPhotos, ::openArtist) { artistMenu = false }
    menu?.let { song -> SongOptionsSheet(song, navController, context, onDismiss = { menu = null }) }
    savedIn?.let { song -> SavedInSheet(song = song, context = context, onDismiss = { savedIn = null }) }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun PlaybackException.isDeniedStoryAudio(): Boolean =
    generateSequence<Throwable>(this) { it.cause }
        .filterIsInstance<androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException>()
        .firstOrNull()?.responseCode in listOf(401, 403, 404, 410)

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private class StorySlot(var url: String? = null, var fallback: MediaSource? = null)

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

internal object StoryMediaCache {
    fun musicSource(context: android.content.Context) = ProgressiveMediaSource.Factory(
        factory(context, video = false, music = true),
        androidx.media3.extractor.DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true))
        .setLoadErrorHandlingPolicy(com.music.spotui.audio.MusicLoadErrorPolicy { true })

    private var cache: androidx.media3.datasource.cache.SimpleCache? = null

    @Synchronized fun factory(context: android.content.Context, video: Boolean, music: Boolean = false): androidx.media3.datasource.DataSource.Factory {
        val upstream = if (video) DefaultDataSource.Factory(context,
            androidx.media3.datasource.DefaultHttpDataSource.Factory().setUserAgent(PodcastVideoStreams.USER_AGENT))
        else DefaultDataSource.Factory(context)
        val store = cache ?: runCatching {
            androidx.media3.datasource.cache.SimpleCache(
                java.io.File(context.cacheDir, "story_media"),
                androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor(16L * 1024 * 1024),
                androidx.media3.database.StandaloneDatabaseProvider(context),
            )
        }.getOrNull()?.also { cache = it } ?: return upstream
        if (music) return SongPlayer.storyMusicFactory(context, store)
        return androidx.media3.datasource.cache.CacheDataSource.Factory()
            .setCache(store)
            .setUpstreamDataSourceFactory(upstream)
            .setFlags(androidx.media3.datasource.cache.CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }
}

@Composable
private fun StoryArtistPhotos(artists: List<Pair<String, String>>, podcast: PodcastModel?,
    cache: ExpiringLruCache<String, String>, onOpen: (String, String) -> Unit) {
    Row(Modifier.widthIn(max = 110.dp).horizontalScroll(rememberScrollState()).padding(end = 7.dp),
        horizontalArrangement = Arrangement.spacedBy((-5).dp)) {
        if (podcast != null) StoryArtistAvatar(podcast.name, podcast.coverUri, 28.dp)
        else artists.forEach { (name, id) ->
            StoryArtistAvatar(name, storyArtistPhoto(id, cache), 28.dp) { onOpen(name, id) }
        }
    }
}

@Composable
private fun storyArtistPhoto(id: String, cache: ExpiringLruCache<String, String>): String {
    val photo by produceState(cache.get(id).orEmpty(), id) {
        value = cache.get(id).orEmpty()
        if (value.isEmpty() && id.matches(Regex("[A-Za-z0-9]{22}"))) {
            value = resolveStoryContent(5_000L) {
                withContext(Dispatchers.IO) { com.metrolist.spotify.Spotify.artist(id).getOrNull()?.images?.firstOrNull()?.url }
            }.orEmpty().also { if (it.isNotBlank()) cache.put(id, it) }
        }
    }
    return photo
}

@Composable
@OptIn(ExperimentalGlideComposeApi::class)
private fun StoryArtistAvatar(name: String, photo: String, size: androidx.compose.ui.unit.Dp, open: (() -> Unit)? = null) {
    Box(Modifier.size(size).clip(CircleShape).background(Color(0xFF3A353F))
        .then(if (open != null) Modifier.clickable(onClickLabel = "Abrir perfil de $name", onClick = open) else Modifier),
        contentAlignment = Alignment.Center) {
        if (photo.isNotBlank()) GlideImage(photo, name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Text(name.take(1).uppercase(), color = Color.White, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun followedArtistIds(): Set<String> {
    val context = LocalContext.current
    val contextApi = remember(context) { Api(context.applicationContext) }
    val followed by produceState(emptySet<String>(), contextApi) {
        value = withContext(Dispatchers.IO) { contextApi.storedFollowedArtists().orEmpty().map { it.id }.toSet() }
        value = withContext(Dispatchers.IO) { contextApi.getFollowedArtists().map { it.id }.toSet() }
    }
    return followed
}

@Composable
internal fun rememberSongArtists(active: SongsModel, music: Boolean): List<Pair<String, String>> {
    val metadata = remember(active.singer, active.artistIds) {
        songArtistCredits(active.singer, active.artistIds)
    }
    val artists by key(active.url, active.spotifyTrackId, music, metadata) { produceState(metadata, metadata) {
        value = metadata
        val id = SpotifySync.cleanTrackId(active.spotifyTrackId.ifBlank {
            active.url.substringBefore('|').takeIf { it.startsWith("spotify:track:") }.orEmpty()
        })
        if (music && (metadata.isEmpty() || metadata.any { it.second.isBlank() }) &&
            id.matches(Regex("[A-Za-z0-9]{22}"))) {
            value = withContext(Dispatchers.IO) {
                withTimeoutOrNull(5_000L) { com.metrolist.spotify.Spotify.track(id).getOrNull()?.artists }
                    .orEmpty().map { it.name to it.id.orEmpty() }.ifEmpty { metadata }
            }
        }
    } }
    return artists
}

@Composable
internal fun SongArtistsSheet(artists: List<Pair<String, String>>, open: (String, String) -> Unit, close: () -> Unit) {
    val choices = remember { mutableStateMapOf<String, Boolean>() }
    val cache = remember { ExpiringLruCache<String, String>(100, 30 * 60_000L) }
    StoryArtistsSheet(artists, followedArtistIds(), choices, cache, open, close)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun StoryArtistsSheet(artists: List<Pair<String, String>>, followed: Set<String>, choices: MutableMap<String, Boolean>,
    cache: ExpiringLruCache<String, String>, open: (String, String) -> Unit, close: () -> Unit) {
    ModalBottomSheet(onDismissRequest = close, containerColor = Color(0xFF211F23)) {
        Column(Modifier.fillMaxWidth().heightIn(max = 440.dp).verticalScroll(rememberScrollState())
            .navigationBarsPadding().padding(horizontal = 20.dp, vertical = 12.dp)) {
            Text("Artistas", color = Color.White, style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold, modifier = Modifier.padding(bottom = 10.dp))
            artists.forEach { (name, id) ->
                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    StoryArtistAvatar(name, storyArtistPhoto(id, cache), 44.dp) { open(name, id) }
                    Text(name, color = Color.White, modifier = Modifier.weight(1f).clickable { open(name, id) }.padding(horizontal = 12.dp))
                    StoryArtistFollowButton(name to id, followed, choices)
                }
            }
        }
    }
}

@Composable
private fun StoryArtistFollowButton(artist: Pair<String, String>, followed: Set<String>, choices: MutableMap<String, Boolean>) {
    val (name, id) = artist
    if (!id.matches(Regex("[A-Za-z0-9]{22}"))) return
    val context = LocalContext.current
    val revision by com.music.spotui.data.preferences.followedArtistRevision.collectAsState()
    val local = remember(context, id, revision) { isArtistFollowed(context, id) }
    val pending by produceState<Boolean?>(null, id, revision) {
        value = withContext(Dispatchers.IO) { com.music.spotui.data.api.SpotifyPendingWrites.desired(context, "artist", id) }
    }
    val following = choices[id] ?: pending ?: (local || id in followed)
    StoryFollowControl(following) {
        choices[id] = !following
        if (following) removeFollowedArtist(context, id) else addFollowedArtist(context, id, name)
        SpotifySync.setArtistFollowed(context, id, !following)
    }
}

@Composable
private fun StoryPodcastFollowButton(podcast: PodcastModel) {
    val context = LocalContext.current
    val revision by SubscribedPodcastPref.revision.collectAsState()
    val following = remember(context, podcast.id, revision) { SubscribedPodcastPref.isPodcastSubscribed(context, podcast.id) }
    StoryFollowControl(following) { SubscribedPodcastPref.toggleSubscribedPodcast(context, podcast) }
}

@Composable
private fun StoryFollowControl(following: Boolean, onClick: () -> Unit) {
    StoryActionButton(
        uiLocalized(if (following) "Following" else "Follow"),
        if (following) StoryActionStyle.Following else StoryActionStyle.Follow,
        onClick,
    )
}

private enum class StoryActionStyle { Browse, Follow, Following }

@Composable
private fun StoryActionButton(label: String, style: StoryActionStyle, onClick: () -> Unit) {
    val border = Color.White.copy(alpha = if (style == StoryActionStyle.Following) .92f else .64f)
    val fill = when (style) {
        StoryActionStyle.Browse -> Color.White.copy(alpha = .14f)
        StoryActionStyle.Follow -> Color.Black.copy(alpha = .2f)
        StoryActionStyle.Following -> Color.Black.copy(alpha = .34f)
    }
    Box(Modifier.heightIn(min = 48.dp).clip(CircleShape)
        .clickable(role = Role.Button, onClick = onClick), contentAlignment = Alignment.Center) {
        Row(
            Modifier.heightIn(min = 29.dp).border(1.dp, border, CircleShape)
                .background(fill, CircleShape).padding(horizontal = 11.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(label, color = Color.White, maxLines = 1, fontWeight = FontWeight.SemiBold,
                style = MaterialTheme.typography.labelMedium)
            if (style == StoryActionStyle.Browse) {
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null,
                    modifier = Modifier.size(13.dp), tint = Color.White)
            }
        }
    }
}

private fun storyLink(song: SongsModel): String? = when {
    song.url.startsWith("yt_ep:") -> song.url.removePrefix("yt_ep:").substringBefore('|')
        .takeIf { it.matches(Regex("[A-Za-z0-9_-]{11}")) }?.let { "https://www.youtube.com/watch?v=$it" }
    song.url.startsWith("episode:") -> song.url.removePrefix("episode:")
        .takeIf { it.matches(Regex("[A-Za-z0-9]{22}")) }?.let { "https://open.spotify.com/episode/$it" }
    else -> SpotifySync.cleanTrackId(song.spotifyTrackId)
        .takeIf { it.matches(Regex("[A-Za-z0-9]{22}")) }?.let { "https://open.spotify.com/track/$it" }
}

internal suspend fun resolveStoryContent(timeoutMs: Long, resolve: suspend () -> String?): String? =
    withTimeoutOrNull(timeoutMs) {
        try {
            resolve()
        } catch (cancelled: CancellationException) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            null
        } catch (failure: Exception) {
            android.util.Log.d("CollectionStories", "Preview source unavailable", failure)
            null
        }
    }

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
private fun StoryVideo(player: Player, modifier: Modifier, onFirstFrame: () -> Unit) {
    val context = LocalContext.current
    val view = remember(context) {
        android.view.LayoutInflater.from(context).inflate(com.music.spotui.R.layout.story_video_view, null) as PlayerView
    }
    DisposableEffect(view, player) {
        val listener = object : Player.Listener {
            override fun onRenderedFirstFrame() = onFirstFrame()
        }
        player.addListener(listener)
        view.player = player
        onDispose {
            player.removeListener(listener)
            view.player = null
        }
    }
    AndroidView(factory = { view }, modifier = modifier)
}
