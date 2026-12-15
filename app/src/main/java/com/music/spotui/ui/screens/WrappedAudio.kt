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
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.music.spotui.data.entity.SongsModel
import com.music.spotui.di.SongPlayer
import com.music.spotui.ui.components.*
import kotlinx.coroutines.*

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
internal fun WrappedAudio(song: SongsModel?, next: SongsModel?, muted: Boolean, stopped: Boolean): Boolean {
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
    var ready by remember(song?.url) { mutableStateOf(false) }
    var active by remember(lifecycle) { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    val shouldPlay by rememberUpdatedState(active && !muted && !stopped)
    val cache = remember { mutableMapOf<String, Deferred<String?>>() }
    val scope = rememberCoroutineScope()
    fun resolve(track: SongsModel) = cache.getOrPut(track.url) {
        scope.async(Dispatchers.IO) {
            try {
                withTimeoutOrNull(10000L) { SongPlayer.resolveCollectionStory(track, context) }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
        }
    }
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            active = true
            try { awaitCancellation() } finally { active = false }
        }
    }
    var attempt by remember(song?.url, active) { mutableIntStateOf(0) }
    var failed by remember(song?.url, active) { mutableStateOf(false) }
    LaunchedEffect(song?.url, active, failed) {
        if (failed && active && song != null && attempt == 0) {
            delay(350)
            cache.remove(song.url)
            attempt++
        }
    }
    LaunchedEffect(song?.url, active, attempt) {
        failed = false
        player.stop()
        player.clearMediaItems()
        ready = false
        if (!active || song == null) {
            cache.values.forEach { it.cancel() }
            cache.clear()
            return@LaunchedEffect
        }
        cache.keys.toList().filter { it != song.url && it != next?.url && cache[it]?.isActive == true }
            .forEach { cache.remove(it)?.cancel() }
        val url = resolve(song).await() ?: run { cache.remove(song.url); failed = true; return@LaunchedEffect }
        val factory = withContext(Dispatchers.IO) { ProgressiveMediaSource.Factory(StoryMediaCache.factory(context, false)) }
        val start = storyStartPosition(song.durationMs.toLong())
        val source = factory.createMediaSource(MediaItem.fromUri(url))
        val media = if (start > 0) ClippingMediaSource.Builder(source)
            .setStartPositionMs(start).setEndPositionMs(start + STORY_DURATION_MS).build() else source
        player.setMediaSource(media)
        player.playWhenReady = shouldPlay
        player.prepare()
        ready = true
    }
    LaunchedEffect(ready, active, muted, stopped, next?.url) {
        if (ready) player.playWhenReady = shouldPlay
        if (ready && shouldPlay && next != null && next.url != song?.url) {
            delay(650)
            resolve(next)
        }
    }
    var playing by remember { mutableStateOf(false) }
    val onFailure by rememberUpdatedState({ failed = true })
    DisposableEffect(player) {
        val restore = SongPlayer.pauseForCollectionStories()
        val listener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) { onFailure() }
            override fun onIsPlayingChanged(isPlaying: Boolean) { playing = isPlaying }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
            restore()
        }
    }
    return playing
}
