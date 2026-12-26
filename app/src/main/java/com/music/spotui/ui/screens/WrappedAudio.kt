package com.music.spotui.ui.screens

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.*
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ClippingMediaSource
import com.music.spotui.data.entity.SongsModel
import com.music.spotui.di.SongPlayer
import com.music.spotui.ui.components.*
import kotlinx.coroutines.*

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
internal fun WrappedAudio(song: SongsModel?, next: SongsModel?, muted: Boolean, stopped: Boolean): Boolean {
    DisposableEffect(Unit) {
        val restore = SongPlayer.pauseForCollectionStories()
        onDispose { restore() }
    }
    var playing = false
    var started by remember(song?.url) { mutableStateOf(false) }
    LaunchedEffect(muted) { if (muted) started = true }
    // A prepared player follows its URL when the next page becomes current.
    for (track in listOfNotNull(song, next.takeIf { started || song == null }).distinctBy { it.url }) {
        val current = track.url == song?.url
        val audible = key(track.url) { WrappedClip(track, current && !muted && !stopped) }
        if (current) playing = audible
        if (current && audible) LaunchedEffect(track.url) { started = true }
    }
    return playing
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
private fun WrappedClip(song: SongsModel, requested: Boolean): Boolean {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val player = remember {
        ExoPlayer.Builder(context).setLoadControl(DefaultLoadControl.Builder()
            .setBufferDurationsMs(2500, 12000, 350, 700).build()).build().apply {
            setAudioAttributes(AudioAttributes.DEFAULT, true)
            setHandleAudioBecomingNoisy(true)
            repeatMode = Player.REPEAT_MODE_ONE
        }
    }
    var currentUrl by remember { mutableStateOf<String?>(null) }
    var rejected by remember { mutableStateOf<String?>(null) }
    var clipFromStart by remember { mutableStateOf(false) }
    var ready by remember(song.url) { mutableStateOf(false) }
    var active by remember(lifecycle) { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    val shouldPlay by rememberUpdatedState(active && requested)
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            active = true
            try { awaitCancellation() } finally { active = false }
        }
    }
    var attempt by remember(song.url, active) { mutableIntStateOf(0) }
    var failed by remember(song.url, active) { mutableStateOf(false) }
    LaunchedEffect(song.url, active, failed) {
        if (failed && active && attempt < 2) {
            delay(350)
            attempt++
        }
    }
    LaunchedEffect(song.url, active, attempt) {
        failed = false
        player.stop()
        player.clearMediaItems()
        ready = false
        if (!active) return@LaunchedEffect
        val url = resolveStoryContent(STORY_LOOKUP_MS) {
            withContext(Dispatchers.IO) {
                SongPlayer.resolveCollectionStory(song, context, rejected)
            }
        } ?: run { failed = true; return@LaunchedEffect }
        rejected = null
        currentUrl = url
        val factory = withContext(Dispatchers.IO) { StoryMediaCache.musicSource(context) }
        val start = if (clipFromStart) 0L else storyStartPosition(song.durationMs.toLong())
        val source = factory.createMediaSource(MediaItem.fromUri(url))
        val media = ClippingMediaSource.Builder(source)
            .setStartPositionMs(start).setEndPositionMs(start + STORY_DURATION_MS).build()
        player.setMediaSource(media)
        player.playWhenReady = shouldPlay
        player.prepare()
        ready = true
    }
    LaunchedEffect(ready, active, requested) {
        if (ready) player.playWhenReady = shouldPlay
    }
    var playing by remember { mutableStateOf(false) }
    var buffering by remember { mutableStateOf(false) }
    LaunchedEffect(buffering, requested, active, ready, attempt) {
        if (buffering && requested && active && ready) {
            delay(STORY_BUFFER_MS)
            if (player.playbackState == Player.STATE_BUFFERING) {
                player.stop()
                failed = true
            }
        }
    }
    val onFailure by rememberUpdatedState({ error: PlaybackException ->
        if (error.isDeniedStoryAudio()) rejected = currentUrl
        if (error.errorCode == PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE ||
            generateSequence<Throwable>(error) { it.cause }.any { it is ClippingMediaSource.IllegalClippingException })
            clipFromStart = true
        failed = true
    })
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) { onFailure(error) }
            override fun onPlaybackStateChanged(playbackState: Int) { buffering = playbackState == Player.STATE_BUFFERING }
            override fun onIsPlayingChanged(isPlaying: Boolean) { playing = isPlaying }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }
    return playing
}
