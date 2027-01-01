package com.music.spotui.ui.notification

import android.app.PendingIntent
import android.app.NotificationManager
import android.app.NotificationChannel
import android.os.Build
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.media3.session.MediaStyleNotificationHelper
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.view.KeyEvent
import androidx.compose.runtime.snapshotFlow
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import com.music.spotui.MainActivity
import com.music.spotui.R
import com.music.spotui.data.api.Api
import com.music.spotui.data.api.Response
import com.music.spotui.data.entity.SongsModel
import com.music.spotui.di.CurrentSongState
import com.music.spotui.di.RepeatMode
import com.music.spotui.di.SongPlayer
import com.music.spotui.di.SpotifyWebPlayer
import com.music.spotui.ui.repository.AppRepository
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import com.music.spotui.data.api.LibraryCatalogCache
import com.music.spotui.data.api.SpotifySession
import com.music.spotui.data.api.SpotifySync
import javax.inject.Inject

/**
 * Hosts a [MediaSession] over the app's single ExoPlayer (owned by [SongPlayer]).
 * This is what surfaces the track in the system notification center / lock screen
 * and routes the notification's transport controls (play/pause/seek/next/prev)
 * back into playback. Next/previous are wired to the in-app queue because our
 * player only ever holds one resolved stream at a time (YouTube URLs are resolved
 * lazily per track), so we advance the queue ourselves rather than via a playlist.
 *
 * It is a [MediaLibraryService] (not just a session service) so Android Auto can
 * browse the library — Liked Songs, Downloads, playlists and albums — and start
 * playback from the car.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@AndroidEntryPoint
class PlaybackService : MediaLibraryService() {

    @Inject
    lateinit var currentSongState: CurrentSongState

    @Inject
    lateinit var repository: AppRepository

    private var mediaSession: MediaLibrarySession? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    // Android Auto's legacy MediaBrowser can BLOCK the main thread while
    // waiting for onGetChildren. Never complete that future on the main thread:
    // doing so deadlocks browsing, leaving only the "Now playing" screen.
    private val carBrowseScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var notificationRefreshJob: kotlinx.coroutines.Job? = null
    private var taskRemovalCheckJob: kotlinx.coroutines.Job? = null
    private var initialized = false
    private var startedForPlayback = false
    private var closing = false
    private var ownsPlaybackForeground = false

    companion object {
        // Media3's default notification ID, so Android never shows two media cards.
        private const val PLAYBACK_NOTIFICATION_ID = 1001
        private const val PLAYBACK_NOTIFICATION_CHANNEL = "spotui_media_playback"
        private const val ACTION_NOTIFICATION_TOGGLE = "com.music.spotui.action.NOTIFICATION_TOGGLE"
        private const val ACTION_NOTIFICATION_PREVIOUS = "com.music.spotui.action.NOTIFICATION_PREVIOUS"
        private const val ACTION_NOTIFICATION_NEXT = "com.music.spotui.action.NOTIFICATION_NEXT"
        private const val ACTION_NOTIFICATION_CLOSE = "com.music.spotui.action.NOTIFICATION_CLOSE"

        // Android Auto browse tree
        private const val ROOT = "root"
        private const val NODE_HOME = "auto_home"
        private const val NODE_PINNED = "auto_pinned"
        private const val NODE_RECENTS = "auto_recents"
        private const val NODE_LIBRARY = "auto_library"
        private const val NODE_PODCASTS = "auto_podcasts"
        private const val NODE_LOCAL = "auto_local"
        private const val NODE_LIKED = "liked"
        private const val NODE_DOWNLOADS = "downloads"
        private const val NODE_PLAYLISTS = "playlists"
        private const val NODE_ALBUMS = "albums"
        private const val NODE_ARTISTS = "artists"
        private const val NODE_SONGS = "songs"
    }

    /**
     * An ExoPlayer's MediaItem may arrive several seconds after the user presses Play,
     * because Spotidroid resolves remote streams lazily. Media3's automatic notification
     * refuses an empty timeline, so it cannot protect the service during that window.
     * The service owns ONE real MediaStyle notification for the Media3 session instead.
     * This is a real foreground MEDIA_PLAYBACK service, not a second player or a dummy
     * high-priority notification.
     */
    private fun playbackShouldOwnForeground(): Boolean =
        SongPlayer.isResolvingOrPlaying() || SongPlayer.isPreparingTrack() ||
            (ownsPlaybackForeground && SongPlayer.isWaitingForTransientAudioFocus()) ||
            SongPlayer.isCrossfadeActive() || SpotifyWebPlayer.isPlaying ||
            (SongPlayer.exoPlayer?.playWhenReady == true &&
                SongPlayer.exoPlayer?.playbackState != Player.STATE_ENDED)

    private fun createPlaybackNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(
                NotificationChannel(
                    PLAYBACK_NOTIFICATION_CHANNEL,
                    "Reproducción de Spotidroid",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Controles de música y podcasts en reproducción"
                    setShowBadge(false)
                    lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
                }
            )
        }
    }

    private fun mediaAction(action: String, requestCode: Int): PendingIntent =
        PendingIntent.getService(
            this, requestCode,
            Intent(this, PlaybackService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    private fun buildPlaybackNotification(session: MediaSession, foreground: Boolean): android.app.Notification {
        val isActive = SongPlayer.isResolvingOrPlaying() || SpotifyWebPlayer.isPlaying
        val title = currentSongState.title.value.ifBlank { "Spotidroid" }
        val artist = currentSongState.singer.value.ifBlank { "Música y podcasts" }
        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, PLAYBACK_NOTIFICATION_CHANNEL)
            .setSmallIcon(R.drawable.ic_spotui_notification_monochrome)
            .setContentTitle(title)
            .setContentText(artist)
            .setLargeIcon(currentArtwork()?.bitmap)
            .setContentIntent(openApp)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOnlyAlertOnce(true)
            .setOngoing(foreground)
            .setShowWhen(false)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(android.R.drawable.ic_media_previous, "Anterior",
                mediaAction(ACTION_NOTIFICATION_PREVIOUS, 110))
            .addAction(
                if (isActive) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                if (isActive) "Pausar" else "Reproducir",
                mediaAction(ACTION_NOTIFICATION_TOGGLE, 111)
            )
            .addAction(android.R.drawable.ic_media_next, "Siguiente",
                mediaAction(ACTION_NOTIFICATION_NEXT, 112))
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cerrar",
                mediaAction(ACTION_NOTIFICATION_CLOSE, 113))
            // MediaStyle with Media3's platform token is essential on Android 13+:
            // SystemUI builds the media controls from the live MediaSession.
            .setStyle(
                MediaStyleNotificationHelper.MediaStyle(session)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .build()
    }

    private fun scheduleMediaNotificationRefresh() {
        notificationRefreshJob?.cancel()
        notificationRefreshJob = serviceScope.launch {
            // Do not postpone notifications repeatedly during buffering/crossfade.
            kotlinx.coroutines.delay(70L)
            mediaSession?.let { session ->
                runCatching { updateOwnedPlaybackNotification(session) }
                    .onFailure { android.util.Log.e("SpotidroidLifecycle", "media_notification_error", it) }
            }
        }
    }

    private fun updateOwnedPlaybackNotification(session: MediaSession) {
        if (closing || !ManualPlaybackRun.opened) return
        val active = playbackShouldOwnForeground()
        val hasTrack = currentSongState.songUrl.value.isNotBlank() ||
            currentSongState.queue.value.isNotEmpty() || SpotifyWebPlayer.isPlaying
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!active && !hasTrack) {
            if (ownsPlaybackForeground) {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                ownsPlaybackForeground = false
            }
            manager.cancel(PLAYBACK_NOTIFICATION_ID)
            return
        }
        val notification = buildPlaybackNotification(session, foreground = active)
        if (active) {
            try {
                // Bind-only services may be demoted when the Activity goes away.
                // Explicit promotion keeps playback perceptible to Android's LMK.
                ServiceCompat.startForeground(
                    this, PLAYBACK_NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
                if (!ownsPlaybackForeground) {
                    android.util.Log.i("SpotidroidLifecycle", "media_fgs_active=true")
                }
                ownsPlaybackForeground = true
                if (!startedForPlayback) {
                    startService(Intent(this, PlaybackService::class.java))
                    startedForPlayback = true
                }
            } catch (error: Exception) {
                // Background starts may be restricted by the OS. Preserve playback
                // and report the real exception rather than crashing our process.
                android.util.Log.e("SpotidroidLifecycle", "media_fgs_promotion_failed", error)
                runCatching { manager.notify(PLAYBACK_NOTIFICATION_ID, notification) }
            }
        } else {
            if (ownsPlaybackForeground) {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
                ownsPlaybackForeground = false
            }
            // A paused player remains visible but is no longer kept alive as an FGS.
            runCatching { manager.notify(PLAYBACK_NOTIFICATION_ID, notification) }
        }
    }

    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        // Intentionally take ownership of this single notification, as allowed by
        // MediaSessionService. Calling super here would allow Media3 to demote it
        // while a YouTube URL is still resolving or a crossfade swaps players.
        runCatching { updateOwnedPlaybackNotification(session) }
            .onFailure { android.util.Log.e("SpotidroidLifecycle", "onUpdateNotification failed", it) }
    }

    // Keep each media ID attached to the queue it came from.
    private data class BrowseTrack(val queue: List<SongsModel>, val index: Int) {
        val song get() = queue[index]
    }
    private val trackById = android.util.LruCache<String, BrowseTrack>(6_000)
    private val folderById = android.util.LruCache<String, MediaItem>(1_500)
    private val searchCache = android.util.LruCache<String, List<MediaItem>>(12)
    private var webPlayer: WebMediaPlayer? = null
    private var showingWeb = false

    private val errorRetryCounts = java.util.concurrent.ConcurrentHashMap<String, Int>()

    private val playerListener = object : Player.Listener {
        private var bufferingSince = 0L
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            ensureCurrentArtwork()
        }

        override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
            ensureCurrentArtwork()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if(com.music.spotui.sync.CloudPlayback.remotePlaying()!=null)return
            scheduleMediaNotificationRefresh()
            currentSongState.updateBufferingState(playbackState == Player.STATE_BUFFERING)
            val now = android.os.SystemClock.elapsedRealtime()
            if (playbackState == Player.STATE_BUFFERING) {
                if (bufferingSince == 0L) bufferingSince = now
            } else if (bufferingSince != 0L) {
                val elapsed = now - bufferingSince
                bufferingSince = 0L
                if (elapsed >= 800L && playbackState == Player.STATE_READY && SongPlayer.getCurrentPosition() > 0) {
                    SongPlayer.recordAudioIncident("Recarga de " + elapsed + " ms en " +
                        SongPlayer.getCurrentPosition() / 1000 + " s, reserva " +
                        (SongPlayer.exoPlayer?.totalBufferedDuration ?: 0L) / 1000 + " s")
                }
                if (elapsed >= 800L) PlaybackLifecycleDiagnostics.record(applicationContext,
                    "buffering durationMs=$elapsed nextState=$playbackState")
            }
            // ExoPlayer's WAKE_MODE_LOCAL is responsible for the CPU wake lock.
            // No 12-hour application-held wake locks are needed here.
            if (playbackState == Player.STATE_ENDED) {
                if (!SongPlayer.wantsCurrentAudio()) return
                // Ignore a stale END from the outgoing track while a replacement
                // stream is being resolved; SongPlayer owns its failure fallback.
                if (!SongPlayer.confirmedEnd()) return
                if (SongPlayer.isCrossfadeActive()) {
                    // If the next player is already ready, hand off now instead
                    // of suppressing ENDED and waiting for a delayed fade timer.
                    if (SongPlayer.promoteReadyCrossfadeOnEnd()) return
                    val sec = SongPlayer.getSecondaryPlayerForService()
                    if (sec != null && (sec.isPlaying || sec.playbackState == Player.STATE_READY || sec.playbackState == Player.STATE_BUFFERING)) {
                        // Secondary player is actively transitioning or buffering, ignore old player STATE_ENDED
                        return
                    } else {
                        // Secondary player is missing or stalled, cancel crossfade so fallback advance can proceed
                        SongPlayer.cancelCrossfadeFromService()
                    }
                }
                errorRetryCounts.clear()
                when (currentSongState.repeat.value) {
                    RepeatMode.ONE -> {
                        val p = SongPlayer.exoPlayer
                        if (p != null) {
                            SongPlayer.repeatListeningSession()
                            p.seekTo(0)
                            p.play()
                        } else {
                            val queue = currentSongState.queue.value
                            if (queue.isNotEmpty()) {
                                val curId = currentSongState.songId.value
                                val cur = currentSongState.currentQueueIndex().coerceIn(0, queue.size - 1)
                                val song = queue[cur]
                                SongPlayer.playSong(song.url, applicationContext, "song/${song.id}")
                            }
                        }
                    }

                    RepeatMode.ALL -> {
                        advance(forward = true)
                    }

                    RepeatMode.OFF -> {
                        val queue = currentSongState.queue.value
                        if (queue.isNotEmpty()) {
                            val curId = currentSongState.songId.value
                            val cur = currentSongState.currentQueueIndex().coerceIn(0, queue.size - 1)
                            if (cur < queue.size - 1) {
                                advance(forward = true)
                            }
                        }
                    }
                }
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            scheduleMediaNotificationRefresh()
            android.util.Log.w("SpotidroidTransition", "session underlying playWhenReady=$playWhenReady reason=$reason " +
                "state=${SongPlayer.exoPlayer?.playbackState}, crossfade=${SongPlayer.isCrossfadeActive()}")
        }

        override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
            android.util.Log.w("SpotidroidTransition", "session underlying suppression=$playbackSuppressionReason " +
                "state=${SongPlayer.exoPlayer?.playbackState}, crossfade=${SongPlayer.isCrossfadeActive()}")
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            scheduleMediaNotificationRefresh()
            android.util.Log.i("SpotidroidTransition", "session underlying isPlaying=$isPlaying " +
                "state=${SongPlayer.exoPlayer?.playbackState}, crossfade=${SongPlayer.isCrossfadeActive()}")
            // Mirror ExoPlayer's real play/pause state into the in-app UI so the
            // on-screen play button stays in sync when the notification controls are used.
            // Ignore transient stops/pauses from the outgoing player during an active crossfade.
            if (SongPlayer.isCrossfadeActive()) return
            SongPlayer.recordAudibleState(isPlaying)
            if (!isPlaying && SongPlayer.isPreparingTrack()) return
            // Do not leak a manual wake lock across an entire playback session.
            if (!isPlaying) {
                PlaybackLifecycleDiagnostics.record(applicationContext,
                    "player_not_playing state=${SongPlayer.exoPlayer?.playbackState} " +
                    "ready=${SongPlayer.exoPlayer?.playWhenReady}")
            }
            if (!showingWeb) currentSongState.updatePlayingState(isPlaying)
            com.music.spotui.sync.GoogleDeviceSync.onPlaybackActivityChanged()
        }

        override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
            if(com.music.spotui.sync.CloudPlayback.remotePlaying()!=null)return
            // Ignore late errors from an outgoing source while the next stream
            // is being resolved: its metadata/queue now belongs to a new episode.
            if (!SongPlayer.handlesCurrentPlayerOutcome()) return
            // Video is optional. The MediaSession must not skip an episode simply
            // because the selected YouTube video stream is unavailable/expired.
            if (com.music.spotui.ui.screens.PodcastVideoSession.player === SongPlayer.exoPlayer &&
                com.music.spotui.ui.screens.PodcastVideoSession.activeVideoId != null) {
                android.util.Log.w("PlaybackService", "A/V source failed; falling back to podcast audio", error)
                com.music.spotui.ui.screens.PodcastVideoSession.stop()
                SongPlayer.disablePodcastVideo()
                return
            }
            if (SongPlayer.isCrossfadeActive()) {
                android.util.Log.w("PlaybackService", "Outgoing player failed during crossfade; checking incoming player", error)
                // If the incoming player is READY, its promotion is queued on the
                // main looper. If still buffering, SongPlayer's bounded watchdog
                // takes over instead of losing the transition silently.
                SongPlayer.promoteReadyCrossfadeOnEnd()
                return
            }
            android.util.Log.e(
                "PlaybackService",
                "Player error during playback: ${error.message}",
                error
            )
            val selected = currentSongState.queue.value.getOrNull(currentSongState.currentQueueIndex())
            val songUrl = selected?.url ?: currentSongState.songUrl.value
            if (!SongPlayer.handlesCurrentPlayerOutcome(songUrl) || !SongPlayer.wantsCurrentAudio()) return

            val retries = errorRetryCounts[songUrl] ?: 0
            val isIoOrSourceError = error.errorCodeName.contains("IO") ||
                    error.errorCodeName.contains("NETWORK") ||
                    error.errorCodeName.contains("TIMEOUT") ||
                    error.errorCodeName.contains("SOURCE") ||
                    error.errorCodeName.contains("UNSPECIFIED") ||
                    error.errorCodeName.contains("PARSING") ||
                    error.message?.contains("Source error", ignoreCase = true) == true ||
                    error.errorCode in 2000..3999

            val http = generateSequence(error.cause) { it.cause }
                .filterIsInstance<androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException>()
                .firstOrNull()?.responseCode
            val rejectedLink = http in listOf(401, 403, 404, 410)
            val isPodcastEpisode = com.music.spotui.data.preferences.PodcastResumeStore.isEpisode(songUrl)
            val active = SongPlayer.exoPlayer
            val position = SongPlayer.positionForStreamRecovery(songUrl)
            val networkAudio = !isPodcastEpisode &&
                active?.currentMediaItem?.localConfiguration?.uri?.host?.endsWith(".googlevideo.com") == true
            val sameSource = com.music.spotui.audio.PlaybackLoadingPolicy.retrySameSource(
                retries, position, networkAudio, http, error.errorCode
            )
            val incident = "audio error=${error.errorCodeName} http=$http positionMs=$position bufferedMs=${active?.totalBufferedDuration} retry=$retries sameSource=$sameSource"
            SongPlayer.recordAudioIncident(incident, failure = true)
            PlaybackLifecycleDiagnostics.record(applicationContext, incident)
            if (sameSource && active != null) {
                // Media3 enters IDLE after delivering onPlayerError. Retry on the next looper turn.
                val failedUri = active.currentMediaItem?.localConfiguration?.uri
                errorRetryCounts[songUrl] = retries + 1
                android.os.Handler(active.applicationLooper).post {
                    if (SongPlayer.exoPlayer === active && active.currentMediaItem?.localConfiguration?.uri == failedUri &&
                        active.playbackState == Player.STATE_IDLE && SongPlayer.handlesCurrentPlayerOutcome(songUrl) &&
                        SongPlayer.wantsCurrentAudio() && com.music.spotui.sync.CloudPlayback.remotePlaying() == null) {
                        active.seekTo(position)
                        active.prepare()
                        active.play()
                    }
                }
                return
            }
            // A CDN refusal invalidates a signed URL, not the selected YouTube recording.
            val renewing = rejectedLink && networkAudio &&
                active?.currentMediaItem?.localConfiguration?.uri?.let {
                    SongPlayer.rejectSignedAudio(songUrl, it.toString(), applicationContext)
                } == true
            if (!renewing && (rejectedLink || !networkAudio && isIoOrSourceError && retries > 0 && com.music.spotui.sync.ConnectionState.online.value)) {
                SongPlayer.onPlaybackLinkFailed(songUrl, applicationContext)
            }
            if (retries < 2 && isIoOrSourceError && songUrl.isNotBlank()) {
                errorRetryCounts[songUrl] = retries + 1
                android.util.Log.w("PlaybackService", "Transient loading error for $songUrl (attempt ${retries + 1}), retrying playback instead of skipping...")
                // Preserve an arbitrary seek, even if the failed source never reached READY.
                val seekPosition = position
                if (seekPosition > 0L) SongPlayer.setRestorePoint(songUrl, seekPosition)
                if (!renewing) SongPlayer.invalidateResolvedStream(songUrl, preserveMedia = networkAudio && error.errorCode !in 3000..3999)
                val mediaId = selected?.id?.let { "song/$it" }
                    ?: currentSongState.songId.value.takeIf { it != 0 }?.let { "song/$it" }
                SongPlayer.playSong(songUrl, applicationContext, mediaId, isRecovery = true)
                return
            }
            errorRetryCounts.remove(songUrl)
            if (songUrl.isNotBlank() && !renewing) {
                SongPlayer.invalidateResolvedStream(songUrl)
            }
            val message = when {
                isPodcastEpisode -> "No se puede cargar este episodio; vuelve a intentarlo"
                renewing -> "YouTube rechazó el enlace de audio (HTTP " + http + "). Pulsa reproducir para renovarlo."
                else -> null
            }
            SongPlayer.finishFailedPlayback(songUrl, message)
        }
    }

    override fun onCreate() {
        super.onCreate()
        // A browser can be the first component that starts the process. Publish
        // a paused session on the service thread before the first legacy bind.
        initializeSession()
    }

    private fun initializeSession() {
        if (initialized || closing) return
        PlaybackLifecycleDiagnostics.reportPreviousExit(this)
        PlaybackLifecycleDiagnostics.record(this, "service_created")
        SongPlayer.ensureCreated(this)

        // Order notification buttons: [repeat | prev | play/pause | next | close]
        val notificationProvider = object : DefaultMediaNotificationProvider(this) {
            init {
                setSmallIcon(R.drawable.ic_spotui_notification_monochrome)
            }

            override fun getMediaButtons(
                session: MediaSession,
                playerCommands: Player.Commands,
                customLayout: ImmutableList<CommandButton>,
                showPauseButton: Boolean
            ): ImmutableList<CommandButton> {
                val base =
                    super.getMediaButtons(session, playerCommands, customLayout, showPauseButton)
                val repeatBtn = base.find { it.sessionCommand?.customAction == "ACTION_REPEAT" }
                val closeBtn = base.find { it.sessionCommand?.customAction == "ACTION_CLOSE" }
                val transport = base.filter {
                    it.sessionCommand?.customAction != "ACTION_REPEAT" &&
                            it.sessionCommand?.customAction != "ACTION_CLOSE" &&
                            it.sessionCommand?.customAction != "ACTION_NONE"
                }
                return ImmutableList.builder<CommandButton>()
                    .apply { repeatBtn?.let { add(it) } }
                    .addAll(transport)
                    .apply { closeBtn?.let { add(it) } }
                    .build()
            }
        }
        setMediaNotificationProvider(notificationProvider)
        createPlaybackNotificationChannel()
        // Diagnostics only: notification visibility can also be disabled in
        // Android app settings, independently from Media3 foreground handling.
        val notificationsEnabled =
            (getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager)
                .areNotificationsEnabled()
        android.util.Log.i("SpotidroidLifecycle", "system_notifications_enabled=$notificationsEnabled")

        // Let the player advance the in-app queue itself during a crossfade.
        SongPlayer.bindState(currentSongState)
        // Restore once in the session owner. Reopening the UI must never restore over live audio.
        val restoredSong = if (currentSongState.queue.value.isEmpty() && !SongPlayer.isResolvingOrPlaying()) {
            val savedQueue = com.music.spotui.data.preferences.loadLastQueue(applicationContext)
            autoResumePoint(com.music.spotui.data.preferences.loadLastPlayback(applicationContext),
                savedQueue, com.music.spotui.data.preferences.savedPlaybackCursor(applicationContext)
            )?.let { (savedSong, positionMs) ->
                val cursor = com.music.spotui.data.preferences.loadLastQueueIndex(applicationContext, savedQueue, savedSong.id)
                val (restoredQueue, idx) = resumeQueue(savedSong, savedQueue, cursor)
                currentSongState.updateQueue(restoredQueue, isManualEdit = true)
                currentSongState.updateSongState(savedSong.coverUri, savedSong.title,
                    savedSong.singer, false, savedSong.id, idx, savedSong.album)
                SongPlayer.setRestorePoint(savedSong.url, positionMs)
                savedSong
            }
        } else null
        SongPlayer.ensureCreated(this)
        val base = SongPlayer.exoPlayer ?: return
        // Publish an idle timeline for legacy browsers, without opening a network
        // source or taking audio focus. AutoPlayer routes Play through SongPlayer.
        if (base.mediaItemCount == 0 && !SongPlayer.isResolvingOrPlaying()) {
            currentBrowseTrack()?.let { track ->
                val saved = com.music.spotui.data.preferences.loadLastPlayback(applicationContext)
                val position = saved?.takeIf { it.first.url == track.song.url }?.second?.coerceAtLeast(0L) ?: 0L
                SongPlayer.registerTracksForResolution(listOf(track.song), applicationContext)
                val item = playable(track.song)
                base.playWhenReady = false
                base.setMediaItem(item.buildUpon().setUri("spotidroid-resume://item/" + track.song.id).build(), position)
            }
        }
        initialized = true
        base.addListener(playerListener)

        // Tapping the notification opens the app (back on the Now Playing screen).
        val activityIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val sessionActivity = PendingIntent.getActivity(
            this, 0, activityIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        webPlayer = WebMediaPlayer(mainLooper, currentSongState, ::enrichMetadata) { forward -> advance(forward) }

        mediaSession = MediaLibrarySession.Builder(this, wrap(base), LibraryCallback())
            .setSessionActivity(sessionActivity)
            .build()
        scheduleMediaNotificationRefresh()
        serviceScope.launch {
            com.music.spotui.data.preferences.SubscribedPodcastPref.revision.drop(1).collect {
                mediaSession?.notifyChildrenChanged(NODE_PODCASTS, Int.MAX_VALUE, null)
                mediaSession?.notifyChildrenChanged(NODE_HOME, Int.MAX_VALUE, null)
                mediaSession?.notifyChildrenChanged(NODE_LIBRARY, Int.MAX_VALUE, null)
            }
        }

        // The session must see a buffering/play-intent event while the current
        // stream URL is being resolved. Otherwise Media3 may demote the service
        // when the outgoing player pauses, especially under battery restrictions.
        SongPlayer.onPlaybackIntentChanged = {
            activeForwardingPlayer?.dispatchPlaybackRefresh()
            scheduleMediaNotificationRefresh()
        }

        // When a crossfade promotes a new ExoPlayer instance, re-bind the session to it
        // (runs on the main thread; setPlayer is the supported way to swap a session's player).
        SongPlayer.onPlayerCreated = { newPlayer ->
            if (!showingWeb) mediaSession?.player = wrap(newPlayer)
            newPlayer.addListener(playerListener)
            scheduleMediaNotificationRefresh()
        }
        SongPlayer.onPlayerSwapped = { oldPlayer, newPlayer ->
            android.util.Log.i("SpotidroidTransition", "media session swap: " +
                "old=${oldPlayer?.playbackState} new=${newPlayer.playbackState} " +
                "newPlaying=${newPlayer.isPlaying} newWhenReady=${newPlayer.playWhenReady} " +
                "newSuppression=${newPlayer.playbackSuppressionReason}")
            oldPlayer?.removeListener(playerListener)
            if (!showingWeb) {
                val wrapped = wrap(newPlayer)
                mediaSession?.player = wrapped
                activeForwardingPlayer?.dispatchMetadataRefresh()
            }
            newPlayer.addListener(playerListener)
            playerListener.onPlaybackStateChanged(newPlayer.playbackState)
            playerListener.onIsPlayingChanged(newPlayer.isPlaying)
            // Media3 will hold its own playback wake lock after player swap.
            currentSongState.updatePlayingState(newPlayer.isPlaying || newPlayer.playWhenReady)
            scheduleMediaNotificationRefresh()
        }

        // Keep the notification's repeat icon in sync whenever the repeat mode
        // changes from ANY source (full-screen UI, notification button, etc.).
        serviceScope.launch {
            snapshotFlow { currentSongState.repeat.value }
                .distinctUntilChanged()
                .collect { mode ->
                    mediaSession?.setCustomLayout(buildCustomLayout(mode))
                }
        }

        // Cada vez que cambia la canción actual (desde la app, el coche o el crossfade),
        // asegurar que su carátula esté cargada y republicada en la sesión.
        serviceScope.launch {
            snapshotFlow { artworkKey() }
                .distinctUntilChanged()
                .collect { ensureCurrentArtwork() }
        }

        // Re-dispatch metadata and timeline when queue changes
        serviceScope.launch {
            snapshotFlow { currentSongState.queue.value }
                .distinctUntilChanged()
                .collect {
                    activeForwardingPlayer?.dispatchMetadataRefresh()
                }
        }

        // As the hidden web player streams, keep the notification in sync and swap
        // the session between the web player (during web playback) and the ExoPlayer.
        SpotifyWebPlayer.onStateChanged = {
            syncSessionPlayer()
            scheduleMediaNotificationRefresh()
            if (showingWeb) {
                webPlayer?.refresh()
                // Reflect the web player's real play/pause state into the in-app UI
                // so the on-screen icon matches after the notification's pause.
                currentSongState.updatePlayingState(SpotifyWebPlayer.isPlaying)
            }
        }

        // Register a receiver for legacy music control broadcasts used by
        // automation apps (MacroDroid, Tasker, etc.).
        val musicFilter = IntentFilter().apply {
            addAction(Intent.ACTION_MEDIA_BUTTON)
            addAction("com.android.music.musicservicecommand")
            addAction("com.android.music.play")
            addAction("com.android.music.pause")
            addAction("com.android.music.next")
            addAction("com.android.music.previous")
            addAction("com.android.music.togglepause")
            addAction("com.android.music.stop")
        }
        androidx.core.content.ContextCompat.registerReceiver(
            this,
            mediaControlReceiver,
            musicFilter,
            androidx.core.content.ContextCompat.RECEIVER_EXPORTED
        )
        if (restoredSong != null && ManualPlaybackRun.visible &&
            com.music.spotui.data.preferences.isAutoPlayEnabled(applicationContext) &&
            com.music.spotui.data.api.SpotifySession.spDc(applicationContext).isNotBlank()) {
            SongPlayer.playSong(restoredSong.url, applicationContext, "song/${restoredSong.id}")
        }
    }

    /** Point the media session at whichever engine is currently producing audio. */
    private fun syncSessionPlayer() {
        val wantWeb = SongPlayer.webPlaybackActive()
        if (wantWeb == showingWeb) return
        showingWeb = wantWeb
        val session = mediaSession ?: return
        session.player = if (wantWeb) {
            webPlayer ?: return
        } else {
            wrap(SongPlayer.exoPlayer ?: return)
        }
    }

    /**
     * Receives legacy music control broadcasts from automation apps (MacroDroid,
     * Tasker) that use the "com.android.music.musicservicecommand" pattern or
     * direct action intents to control media playback.
     */
    private val mediaControlReceiver: BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!ManualPlaybackRun.opened) return
            android.util.Log.d(
                "PlaybackService",
                "BroadcastReceiver: action=${intent.action} extras=${intent.extras?.keySet()}"
            )
            when (intent.action) {
                Intent.ACTION_MEDIA_BUTTON -> {
                    val keyEvent = intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
                    android.util.Log.d(
                        "PlaybackService",
                        "BroadcastReceiver: ACTION_MEDIA_BUTTON keyCode=${keyEvent?.keyCode}"
                    )
                    if (keyEvent != null && keyEvent.action == KeyEvent.ACTION_DOWN) {
                        when (keyEvent.keyCode) {
                            KeyEvent.KEYCODE_MEDIA_NEXT -> SongPlayer.next(context)
                            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> SongPlayer.previous(context)
                            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> SongPlayer.togglePlay()
                            KeyEvent.KEYCODE_MEDIA_PLAY -> SongPlayer.play()
                            KeyEvent.KEYCODE_MEDIA_PAUSE -> SongPlayer.pause()
                            KeyEvent.KEYCODE_MEDIA_STOP -> SongPlayer.pause()
                        }
                    }
                    if (isOrderedBroadcast) abortBroadcast()
                }

                "com.android.music.musicservicecommand" -> {
                    when (intent.getStringExtra("command")) {
                        "play" -> SongPlayer.play()
                        "pause" -> SongPlayer.pause()
                        "togglepause", "toggle" -> SongPlayer.togglePlay()
                        "next" -> SongPlayer.next(context)
                        "previous" -> SongPlayer.previous(context)
                        "stop" -> SongPlayer.pause()
                    }
                }

                "com.android.music.play" -> SongPlayer.play()
                "com.android.music.pause" -> SongPlayer.pause()
                "com.android.music.next" -> SongPlayer.next(context)
                "com.android.music.previous" -> SongPlayer.previous(context)
                "com.android.music.togglepause" -> SongPlayer.togglePlay()
                "com.android.music.stop" -> SongPlayer.pause()
            }
        }
    }

    private var activeForwardingPlayer: AutoPlayer? = null

    private fun wrap(base: Player): ForwardingPlayer =
        AutoPlayer(base).also { activeForwardingPlayer = it }

    private inner class AutoPlayer(private val base: Player) : ForwardingPlayer(base) {

        // Listeners registrados por la sesión: los guardamos para poder emitir
        // "metadatos cambiados" a mano cuando termina de cargarse la carátula.
        private val sessionListeners = java.util.concurrent.CopyOnWriteArraySet<Player.Listener>()
        private val listenerWrappers = java.util.concurrent.ConcurrentHashMap<Player.Listener, Player.Listener>()

        private fun resumeOnly() = base.currentMediaItem?.localConfiguration?.uri?.scheme == "spotidroid-resume"

        override fun prepare() {
            if (!resumeOnly()) super.prepare()
        }

        override fun setPlayWhenReady(playWhenReady: Boolean) {
            if (playWhenReady) play() else pause()
        }

        override fun getPlaybackState(): Int {
            if (SongPlayer.isCrossfadeActive()) {
                val incoming = SongPlayer.getSecondaryPlayerForService()
                if (incoming != null && incoming.playbackState == Player.STATE_READY) {
                    return Player.STATE_READY
                }
            }
            if (SongPlayer.isCrossfadeActive() || SongPlayer.isResolvingOrPlaying()) {
                val state = super.getPlaybackState()
                if (state == Player.STATE_IDLE || state == Player.STATE_ENDED) {
                    return Player.STATE_BUFFERING
                }
            }
            return if (resumeOnly()) Player.STATE_READY else super.getPlaybackState()
        }

        override fun getPlayWhenReady(): Boolean {
            if (SongPlayer.isCrossfadeActive() || SongPlayer.isPreparingTrack()) return true
            return super.getPlayWhenReady()
        }

        override fun isPlaying(): Boolean {
            if (SongPlayer.isCrossfadeActive()) {
                val incoming = SongPlayer.getSecondaryPlayerForService()
                if (incoming?.isPlaying == true) return true
            }
            // Do not report false playback while resolving as physically playing;
            // PlayWhenReady + buffering express the intention to continue.
            return super.isPlaying()
        }

        override fun addListener(listener: Player.Listener) {
            sessionListeners.add(listener)
            val wrapper = object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (base !== SongPlayer.exoPlayer) return
                    listener.onPlaybackStateChanged(this@AutoPlayer.playbackState)
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (base !== SongPlayer.exoPlayer) return
                    listener.onIsPlayingChanged(this@AutoPlayer.isPlaying)
                }

                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    if (base !== SongPlayer.exoPlayer) return
                    listener.onPlayWhenReadyChanged(this@AutoPlayer.playWhenReady, reason)
                }

                override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
                    if (base !== SongPlayer.exoPlayer) return
                    listener.onPlaybackSuppressionReasonChanged(playbackSuppressionReason)
                }

                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    if (base === SongPlayer.exoPlayer) listener.onMediaItemTransition(mediaItem, reason)
                }

                override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                    if (base === SongPlayer.exoPlayer) listener.onMediaMetadataChanged(this@AutoPlayer.mediaMetadata)
                }

                override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                    if (base === SongPlayer.exoPlayer && !SongPlayer.isCrossfadeActive()) {
                        listener.onPlayerError(error)
                    }
                }

                override fun onEvents(player: Player, events: Player.Events) {
                    if (base === SongPlayer.exoPlayer) listener.onEvents(this@AutoPlayer, events)
                }
            }
            listenerWrappers[listener] = wrapper
            super.addListener(wrapper)
        }

        override fun removeListener(listener: Player.Listener) {
            sessionListeners.remove(listener)
            val wrapper = listenerWrappers.remove(listener)
            if (wrapper != null) {
                super.removeListener(wrapper)
            } else {
                super.removeListener(listener)
            }
        }

        /** Fuerza a la sesión (y por tanto a Android Auto) a releer los metadatos. */
        fun dispatchPlaybackRefresh() {
            val events = Player.Events(
                androidx.media3.common.FlagSet.Builder()
                    .add(Player.EVENT_PLAYBACK_STATE_CHANGED)
                    .add(Player.EVENT_PLAY_WHEN_READY_CHANGED)
                    .add(Player.EVENT_IS_PLAYING_CHANGED)
                    .build()
            )
            sessionListeners.forEach { listener ->
                listener.onPlaybackStateChanged(playbackState)
                listener.onPlayWhenReadyChanged(playWhenReady, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
                listener.onIsPlayingChanged(isPlaying)
                listener.onEvents(this, events)
            }
        }

        fun dispatchMetadataRefresh() {
            val md = mediaMetadata
            val events = Player.Events(
                androidx.media3.common.FlagSet.Builder()
                    .add(Player.EVENT_MEDIA_METADATA_CHANGED)
                    .build()
            )
            sessionListeners.forEach {
                it.onMediaMetadataChanged(md)
                it.onEvents(this, events)
            }
        }

        override fun getMediaMetadata(): MediaMetadata = enrichMetadata(super.getMediaMetadata())

        override fun getCurrentMediaItem(): MediaItem? {
            val item = super.getCurrentMediaItem() ?: return null
            return item.buildUpon()
                .setMediaMetadata(enrichMetadata(item.mediaMetadata))
                .build()
        }

        override fun getAvailableCommands(): Player.Commands =
            super.getAvailableCommands().buildUpon()
                .add(COMMAND_SEEK_TO_NEXT)
                .add(COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                .add(COMMAND_SEEK_TO_PREVIOUS)
                .add(COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                .add(COMMAND_PLAY_PAUSE)
                .add(COMMAND_SET_REPEAT_MODE)
                .build()

        override fun isCommandAvailable(command: Int): Boolean = when (command) {
            COMMAND_SEEK_TO_NEXT, COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            COMMAND_SEEK_TO_PREVIOUS, COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            COMMAND_PLAY_PAUSE, COMMAND_SET_REPEAT_MODE -> true

            else -> super.isCommandAvailable(command)
        }

        override fun getRepeatMode(): Int = when (currentSongState.repeat.value) {
            RepeatMode.OFF -> Player.REPEAT_MODE_OFF
            RepeatMode.ONE -> Player.REPEAT_MODE_ONE
            RepeatMode.ALL -> Player.REPEAT_MODE_ALL
        }

        override fun setRepeatMode(repeatMode: Int) {
            val mode = when (repeatMode) {
                Player.REPEAT_MODE_ONE -> RepeatMode.ONE
                Player.REPEAT_MODE_ALL -> RepeatMode.ALL
                else -> RepeatMode.OFF
            }
            currentSongState.updateRepeatState(mode)
            // Always ensure the underlying ExoPlayer repeatMode stays REPEAT_MODE_OFF.
            // Spotidroid manages single-track / all-track looping at the queue & PlaybackService level.
            // If ExoPlayer itself is set to REPEAT_MODE_ONE or REPEAT_MODE_ALL on a single-item
            // timeline, ExoPlayer silently loops the single item internally and NEVER emits STATE_ENDED.
            base.repeatMode = Player.REPEAT_MODE_OFF
        }

        override fun play() {
            ManualPlaybackRun.startFromController()
            SongPlayer.play()
        }

        // The library callback already installs this queue in SongPlayer. Media3
        // echoes its metadata-only result back into the Player after the callback.
        // Keep those catalogue items out of ExoPlayer's actual one-stream timeline.
        private fun isCatalogQueue(items: List<MediaItem>): Boolean =
            items.isNotEmpty() && items.all { it.localConfiguration == null && it.mediaId.startsWith("song/") }

        override fun setMediaItems(mediaItems: MutableList<MediaItem>) {
            if (!isCatalogQueue(mediaItems)) super.setMediaItems(mediaItems)
        }

        override fun setMediaItems(mediaItems: MutableList<MediaItem>, resetPosition: Boolean) {
            if (!isCatalogQueue(mediaItems)) super.setMediaItems(mediaItems, resetPosition)
        }

        override fun setMediaItems(mediaItems: MutableList<MediaItem>, startIndex: Int, startPositionMs: Long) {
            if (!isCatalogQueue(mediaItems)) super.setMediaItems(mediaItems, startIndex, startPositionMs)
        }

        // MediaSession/Android Auto seeks use the same pending-seek path as the UI.
        // Forwarding a seek to a stale ExoPlayer item would otherwise lose it.
        override fun seekTo(positionMs: Long) {
            if (resumeOnly() && !SongPlayer.isResolvingOrPlaying()) {
                currentBrowseTrack()?.let { SongPlayer.setRestorePoint(it.song.url, positionMs) }
                super.seekTo(positionMs)
            } else SongPlayer.seekTo(positionMs)
        }

        override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
            if (mediaItemIndex == currentMediaItemIndex) seekTo(positionMs)
        }

        override fun pause() {
            SongPlayer.pause()
        }

        override fun hasNextMediaItem() = true
        override fun hasPreviousMediaItem() = true
        override fun seekToNext() = advance(forward = true)
        override fun seekToNextMediaItem() = advance(forward = true)
        override fun seekToPrevious() = advance(forward = false)
        override fun seekToPreviousMediaItem() = advance(forward = false)
    }

    // ── Carátula del "reproduciendo ahora" (Android Auto) ─────────────────

    private data class ArtworkKey(val id: Int, val uri: String)
    private var lastArtworkKey: ArtworkKey? = null
    private var artworkJob: kotlinx.coroutines.Job? = null
    private var artwork: PlaybackArtwork.Presentation? = null

    private fun artworkKey(): ArtworkKey? {
        val id = currentSongState.songId.value.takeIf { it != 0 } ?: return null
        val cover = currentSongState.coverUri.value.ifBlank { currentSong()?.coverUri.orEmpty() }
        return ArtworkKey(id, cover)
    }

    private fun currentArtwork(): PlaybackArtwork.Presentation? =
        artwork.takeIf { lastArtworkKey == artworkKey() }

    /** Canción que la app considera actual, resuelta sin depender de nombres de campos extra. */
    private fun currentSong(): SongsModel? {
        val id = currentSongState.songId.value
        return currentSongState.queue.value.firstOrNull { it.id == id }
    }

    /** Completa los metadatos del item actual con título/artista y los bytes de la carátula. */
    private fun enrichMetadata(base: MediaMetadata): MediaMetadata {
        val song = currentSong()
        val builder = base.buildUpon()
        if (base.title.isNullOrBlank()) builder.setTitle(currentSongState.title.value)
        if (base.artist.isNullOrBlank()) builder.setArtist(currentSongState.singer.value)
        if (base.albumTitle.isNullOrBlank()) builder.setAlbumTitle(song?.album)
        artworkKey()?.let { key ->
            val uri = com.music.spotui.util.ArtworkContentProvider.browseArtworkUri(applicationContext, key.uri)
            if (uri != null) builder.setArtworkUri(uri)
            val presentation = currentArtwork()
            if (presentation != null) {
                builder.setArtworkData(presentation.jpeg, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            }
        }
        return builder.build()
    }

    private fun refreshNowPlayingArtwork() {
        if (showingWeb) webPlayer?.refresh() else activeForwardingPlayer?.dispatchMetadataRefresh()
        scheduleMediaNotificationRefresh()
    }

    /** Publish immediately from metadata, then once more when the real artwork is ready. */
    private fun ensureCurrentArtwork() {
        val key = artworkKey()
        if (lastArtworkKey == key) return
        artworkJob?.cancel()
        lastArtworkKey = key
        artwork = null
        refreshNowPlayingArtwork()
        if (key == null) return
        artworkJob = serviceScope.launch {
            SongPlayer.awaitAudioStartup()
            val loaded = PlaybackArtwork.loadPresentation(applicationContext, key.id, key.uri)
            if (key != artworkKey() || lastArtworkKey != key) return@launch
            artwork = loaded
            if (loaded != null) refreshNowPlayingArtwork()
        }
    }

    /** Advance the in-app queue one step in the given direction and start it. */
    private fun advance(forward: Boolean) {
        ManualPlaybackRun.startFromController()
        if (forward) SongPlayer.next(applicationContext) else SongPlayer.previous(applicationContext)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        // Legacy Auto binds with a placeholder identity. Authorize the real
        // controller in onConnect, keeping browsing separate from starting playback.
        if (closing) return null
        initializeSession()
        return mediaSession
    }



    /**
     * Builds the notification custom layout: [repeat button | close button].
     * The repeat button icon reflects the current [mode].
     */
    private fun buildCustomLayout(mode: RepeatMode): ImmutableList<CommandButton> {
        val repeatIconRes = when (mode) {
            RepeatMode.OFF -> R.drawable.ic_repeat_off
            RepeatMode.ONE -> R.drawable.ic_repeat_one
            RepeatMode.ALL -> R.drawable.ic_repeat
        }
        val repeatLabel = when (mode) {
            RepeatMode.OFF -> "Repeat off"
            RepeatMode.ONE -> "Repeat one"
            RepeatMode.ALL -> "Repeat all"
        }
        val repeatButton = CommandButton.Builder()
            .setDisplayName(repeatLabel)
            .setSessionCommand(SessionCommand("ACTION_REPEAT", Bundle.EMPTY))
            .setIconResId(repeatIconRes)
            .build()

        val shuffleIconRes = if (currentSongState.shuffle.value) R.drawable.ic_player_shuffle else R.drawable.ic_player_shuffle // need to add or check if there is an inactive shuffle icon
        val shuffleLabel = if (currentSongState.shuffle.value) "Shuffle on" else "Shuffle off"
        val shuffleButton = CommandButton.Builder()
            .setDisplayName(shuffleLabel)
            .setSessionCommand(SessionCommand("ACTION_SHUFFLE", Bundle.EMPTY))
            .setIconResId(shuffleIconRes)
            .build()

        val closeButton = CommandButton.Builder()
            .setDisplayName("Close")
            .setSessionCommand(SessionCommand("ACTION_CLOSE", Bundle.EMPTY))
            .setIconResId(R.drawable.ic_close)
            .build()

        return ImmutableList.of(repeatButton, shuffleButton, closeButton)
    }

    private inner class LibraryCallback : MediaLibrarySession.Callback {

        /**
         * Intercept media button events at the earliest point — BEFORE the session
         * checks command availability or calls onPlayerCommandRequest. This ensures
         * next/previous work even when MacroDroid dispatches a key event without
         * being a connected MediaController.
         */
        override fun onMediaButtonEvent(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            intent: Intent,
        ): Boolean {
            val keyEvent = intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
            android.util.Log.d(
                "PlaybackService",
                "onMediaButtonEvent: keyEvent=$keyEvent action=${intent.action}"
            )
            if (keyEvent == null) {
                android.util.Log.w(
                    "PlaybackService",
                    "onMediaButtonEvent: no KeyEvent in intent extras=${intent.extras?.keySet()}"
                )
                return false
            }
            android.util.Log.d(
                "PlaybackService",
                "onMediaButtonEvent: keyCode=${keyEvent.keyCode} action=${keyEvent.action}"
            )
            if (keyEvent.action != KeyEvent.ACTION_DOWN) return false
            when (keyEvent.keyCode) {
                KeyEvent.KEYCODE_MEDIA_NEXT -> {
                    android.util.Log.d(
                        "PlaybackService",
                        "onMediaButtonEvent: handling KEYCODE_MEDIA_NEXT"
                    )
                    SongPlayer.next(applicationContext)
                    return true
                }

                KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                    android.util.Log.d(
                        "PlaybackService",
                        "onMediaButtonEvent: handling KEYCODE_MEDIA_PREVIOUS"
                    )
                    SongPlayer.previous(applicationContext)
                    return true
                }

                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    android.util.Log.d(
                        "PlaybackService",
                        "onMediaButtonEvent: KEYCODE_MEDIA_PLAY_PAUSE (not intercepting)"
                    )
                }
            }
            return false
        }

        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo
        ): MediaSession.ConnectionResult {
            if (!ManualPlaybackRun.opened && controller.packageName != packageName &&
                !controller.isTrusted && !session.isAutoCompanionController(controller) &&
                !session.isAutomotiveController(controller)) return MediaSession.ConnectionResult.reject()
            val baseResult = super.onConnect(session, controller)
            val sessionCommands = baseResult.availableSessionCommands.buildUpon()
                .add(SessionCommand("ACTION_CLOSE", Bundle.EMPTY))
                .add(SessionCommand("ACTION_REPEAT", Bundle.EMPTY))
                .add(SessionCommand("ACTION_SHUFFLE", Bundle.EMPTY))
                .build()

            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(sessionCommands)
                .setAvailablePlayerCommands(baseResult.availablePlayerCommands)
                .setCustomLayout(buildCustomLayout(currentSongState.repeat.value))
                .build()
        }


        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle
        ): ListenableFuture<SessionResult> {
            when (customCommand.customAction) {
                "ACTION_CLOSE" -> {
                    // Never kill the whole Android process (it can corrupt ongoing
                    // writes and bypass service/session cleanup).
                    SongPlayer.stop()
                    startedForPlayback = false
                    pauseAllPlayersAndStopSelf()
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }

                "ACTION_REPEAT" -> {
                    // Cycle OFF → ALL → ONE → OFF (matches full-screen UI)
                    val next = when (currentSongState.repeat.value) {
                        RepeatMode.OFF -> RepeatMode.ALL
                        RepeatMode.ALL -> RepeatMode.ONE
                        RepeatMode.ONE -> RepeatMode.OFF
                    }
                    currentSongState.updateRepeatState(next)
                    // Update the custom layout so the notification icon reflects the new mode
                    val newLayout = buildCustomLayout(next)
                    mediaSession?.setCustomLayout(newLayout)
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }

                "ACTION_SHUFFLE" -> {
                    currentSongState.updateShuffleState(!currentSongState.shuffle.value)
                    val newLayout = buildCustomLayout(currentSongState.repeat.value)
                    mediaSession?.setCustomLayout(newLayout)
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
            }
            return super.onCustomCommand(session, controller, customCommand, args)
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val logoUri = "android.resource://${packageName}/${R.drawable.logo}"
            val extras = Bundle(params?.extras ?: Bundle.EMPTY).apply {
                putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM)
                putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM)
            }
            val resultParams = LibraryParams.Builder().setExtras(extras)
                .setRecent(params?.isRecent == true).setOffline(params?.isOffline == true)
                .setSuggested(params?.isSuggested == true).build()
            return Futures.immediateFuture(LibraryResult.ofItem(folder(if (params?.isRecent == true) "auto_resume" else ROOT, getString(R.string.app_name), logoUri), resultParams))
        }

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = future {
            val children = childrenOf(parentId)
            // Automotive clients are allowed to request small pages (including 1).
            // Returning the complete library regardless of page could make UI freeze.
            val from = page.toLong().coerceAtLeast(0) * pageSize.coerceAtLeast(1)
            val pageItems = if (page < 0 || pageSize <= 0 || from >= children.size) {
                emptyList()
            } else {
                children.drop(from.toInt()).take(pageSize)
            }
            LibraryResult.ofItemList(ImmutableList.copyOf(pageItems), params)
        }

        private suspend fun restoreBrowseTrack(id: String): BrowseTrack? {
            trackById.get(id)?.let { return it }
            val parts = id.split('/')
            if (parts.size != 4 || parts.first() != "browse") return null
            val parent = android.net.Uri.decode(parts[1])
            val index = parts[2].toIntOrNull() ?: return null
            val songId = parts[3].toIntOrNull() ?: return null
            if (parent !in setOf(NODE_LIKED, NODE_DOWNLOADS, NODE_RECENTS, NODE_LOCAL, NODE_SONGS, "auto_episodes") &&
                !parent.startsWith("playlist/") && !parent.startsWith("podcast/") &&
                !parent.startsWith("album/") && !parent.startsWith("artist/")) return null
            val items = childrenOf(parent)
            val actual = restoredBrowseIndex(items.map { it.mediaId.substringAfterLast('/').toIntOrNull() ?: return null },
                index, songId) ?: return null
            return trackById.get(items[actual].mediaId)
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String,
        ): ListenableFuture<LibraryResult<MediaItem>> = future {
            val track = currentBrowseTrack()?.takeIf { mediaId == "song/" + it.song.id }
                ?: restoreBrowseTrack(mediaId)
            val item = track?.let { playable(it.song, mediaId) } ?: folderById.get(mediaId)
                ?: when {
                    mediaId.startsWith("playlist/") -> childrenOf(NODE_PLAYLISTS)
                    mediaId.startsWith("podcast/") -> childrenOf(NODE_PODCASTS)
                    else -> childrenOf(ROOT)
                }.firstOrNull { it.mediaId == mediaId }
            if (item != null) LibraryResult.ofItem(item, null)
            else LibraryResult.ofError(androidx.media3.session.SessionError.ERROR_BAD_VALUE)
        }

        // A browsed track was tapped in the car: queue the list it came from and
        // play through our own engine (streams are resolved lazily per track, so
        // we never hand the session a playlist of URIs).
        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val requested = mediaItems.getOrNull(startIndex) ?: mediaItems.firstOrNull()
            val selection = requested?.let { item ->
                currentBrowseTrack()?.takeIf { item.mediaId == "song/" + it.song.id }
                    ?: trackById.get(item.mediaId)
            }
            if (selection == null && requested != null && requested.mediaId.startsWith("browse/")) {
                return future {
                    val restored = restoreBrowseTrack(requested.mediaId)
                        ?: throw IllegalArgumentException("Saved item no longer available")
                    kotlinx.coroutines.withContext(Dispatchers.Main.immediate) {
                        applySelection(restored, mediaItems, startIndex, startPositionMs)
                    }
                }
            }
            return Futures.immediateFuture(applySelection(selection, mediaItems, startIndex, startPositionMs))
        }

        private fun applySelection(selection: BrowseTrack?, mediaItems: List<MediaItem>,
            startIndex: Int, startPositionMs: Long): MediaSession.MediaItemsWithStartPosition {
            val resolvedQueue: List<MediaItem>
            val resolvedIndex: Int
            if (selection != null) {
                ManualPlaybackRun.startFromController()
                val song = selection.song
                SongPlayer.registerTracksForResolution(listOf(song), applicationContext)
                currentSongState.updateQueue(selection.queue, startSongId = song.id)
                val queue = currentSongState.queue.value
                val idx = queue.indexOfFirst { it.url == song.url }.coerceAtLeast(0)
                currentSongState.updateSongState(
                    song.coverUri, song.title, song.singer, true,
                    song.id, idx, song.album,
                )
                if (com.music.spotui.data.preferences.PodcastResumeStore.isEpisode(song.url)) {
                    PodcastCover.preserve(applicationContext, song)
                }
                ensureCurrentArtwork()
                SongPlayer.playSong(song.url, applicationContext, "song/${song.id}")
                resolvedQueue = listOf(playable(song))
                resolvedIndex = 0
            } else {
                resolvedQueue = mediaItems
                resolvedIndex = startIndex.coerceAtLeast(0)
            }
            return MediaSession.MediaItemsWithStartPosition(resolvedQueue, resolvedIndex, startPositionMs)
        }

        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            isForPlayback: Boolean,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val persisted = com.music.spotui.data.preferences
                .loadLastPlayback(applicationContext)
            val currentQueue = currentSongState.queue.value.ifEmpty {
                com.music.spotui.data.preferences.loadLastQueue(applicationContext)
                    .ifEmpty { persisted?.let { listOf(it.first) }.orEmpty() }
            }
            if (currentQueue.isNotEmpty()) {
                val curId = currentSongState.songId.value
                    .takeIf { it != 0 } ?: persisted?.first?.id
                val idx = currentSongState.currentQueueIndex().takeIf { it in currentQueue.indices }
                    ?: com.music.spotui.data.preferences.loadLastQueueIndex(applicationContext, currentQueue, curId ?: 0)
                val items = listOf(playable(currentQueue[idx]))
                val song = currentQueue[idx]
                val position = if (currentSongState.queue.value.isNotEmpty())
                    SongPlayer.getCurrentPosition().coerceAtLeast(0L)
                else persisted?.second?.coerceAtLeast(0L) ?: 0L

                if (currentSongState.queue.value.isEmpty()) {
                    currentSongState.updateQueue(currentQueue, isManualEdit = true)
                    currentSongState.updateSongState(
                        song.coverUri, song.title, song.singer,
                        false, song.id, idx, song.album
                    )
                }
                if (isForPlayback) {
                    ManualPlaybackRun.startFromController()
                    ensureCurrentArtwork()
                    if (position > 0L) SongPlayer.setRestorePoint(song.url, position)
                    SongPlayer.playSong(song.url, applicationContext, "song/${song.id}")
                }
                return Futures.immediateFuture(
                    MediaSession.MediaItemsWithStartPosition(items, 0, position)
                )
            }
            return super.onPlaybackResumption(mediaSession, controller, isForPlayback)
        }

        override fun onSearch(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<Void>> = future {
            if (query.isNotBlank()) {
                try {
                    val songs = lastSuccess(repository.searchSongs(query)).orEmpty()
                    searchCache.put(query, registerTracks("search/$query", songs))
                    session.notifySearchResultChanged(browser, query, songs.size, params)
                } catch (e: Exception) {
                    android.util.Log.e("PlaybackService", "Error in onSearch for query: $query", e)
                }
            }
            LibraryResult.ofVoid()
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val all = searchCache.get(query).orEmpty()
            val from = page.toLong().coerceAtLeast(0) * pageSize.coerceAtLeast(1)
            val items = if (page < 0 || pageSize <= 0 || from >= all.size) {
                emptyList()
            } else {
                all.drop(from.toInt()).take(pageSize)
            }
            return Futures.immediateFuture(
                LibraryResult.ofItemList(ImmutableList.copyOf(items), params)
            )
        }
    }

    private suspend fun childrenOf(parentId: String): List<MediaItem> = try {
        // Enforce a strict fallback timeout for Android Auto responsiveness
        kotlinx.coroutines.withTimeoutOrNull(8000) {
            when {
                // Four tabs maximum is widely supported by Android Auto.
                parentId == ROOT -> listOf(
                    folder(NODE_HOME, "Inicio", icon = R.drawable.ic_home_filled),
                    folder(NODE_PLAYLISTS, "Tus listas", icon = R.drawable.collection_sort_track),
                    folder(NODE_PODCASTS, "Tus pódcasts", mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS,
                        icon = R.drawable.ic_auto_podcast),
                    folder(NODE_LIBRARY, "Biblioteca")
                )

                parentId == "auto_resume" -> listOfNotNull(resumeItem())
                parentId == NODE_HOME -> listOfNotNull(resumeItem()) + landingCollections(4) + listOf(
                    folder(NODE_RECENTS, "Escuchado recientemente"),
                    folder(NODE_PINNED, "Fijados"),
                    folder(NODE_LIKED, "Canciones que te gustan", icon = R.drawable.collection_heart_saved),
                    folder(NODE_PLAYLISTS, "Tus playlists"),
                    folder(NODE_DOWNLOADS, "Descargas", icon = R.drawable.collection_download),
                    folder(NODE_PODCASTS, "Podcasts", mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS)
                )

                parentId == NODE_LIBRARY -> landingCollections(12) + listOf(
                    folder(NODE_LIKED, "Canciones que te gustan", icon = R.drawable.collection_heart_saved),
                    folder(NODE_PLAYLISTS, "Playlists", icon = R.drawable.collection_sort_track),
                    folder(NODE_ALBUMS, "Álbumes", icon = R.drawable.collection_sort_album, mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS),
                    folder(NODE_ARTISTS, "Artistas", icon = R.drawable.collection_sort_artist, mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_ARTISTS),
                    folder(NODE_PODCASTS, "Podcasts que sigues", icon = R.drawable.ic_auto_podcast, mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS),
                    folder(NODE_DOWNLOADS, "Descargas", icon = R.drawable.collection_download),
                    folder(NODE_LOCAL, "Archivos locales"),
                    folder(NODE_SONGS, "Todas las canciones")
                )

                parentId == NODE_RECENTS -> {
                    val recent = com.music.spotui.data.preferences.getListeningHistory(applicationContext)
                        .take(75)
                        .filter { it.url.isNotBlank() }
                        .distinctBy { it.songId }
                        .map { entry ->
                            SongsModel(
                                id = entry.songId,
                                title = entry.title,
                                singer = entry.singer,
                                album = entry.album,
                                coverUri = entry.image,
                                url = entry.url,
                                spotifyTrackId = entry.spotifyTrackId,
                                durationMs = entry.durationMs.coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
                            )
                        }
                    registerTracks(NODE_RECENTS, recent)
                }

                parentId == NODE_LOCAL -> registerTracks(
                    NODE_LOCAL,
                    com.music.spotui.data.preferences.getLocalSongs(applicationContext)
                )

                parentId == "auto_episodes" -> registerTracks(parentId, recentEpisodes())

                parentId == NODE_PODCASTS -> {
                    val shows = com.music.spotui.data.preferences.SubscribedPodcastPref
                        .getSubscribedPodcasts(applicationContext)
                        .filter { it.id.isNotBlank() }
                    val recent = runCatching { recentEpisodes() }.getOrDefault(emptyList())
                    val shortcut = if (recent.isEmpty()) emptyList() else listOf(
                        folder("auto_episodes", "Últimos episodios", recent.first().coverUri)
                    )
                    shortcut + shows.map { show ->
                            folder(
                                "podcast/${android.net.Uri.encode(show.id)}",
                                show.name,
                                PodcastCover.preferredShowUri(applicationContext, show.id, show.coverUri),
                                mediaType = MediaMetadata.MEDIA_TYPE_PODCAST,
                                subtitle = show.publisher,
                            )
                    }
                }

                parentId.startsWith("podcast/") -> {
                    val id = parentId.removePrefix("podcast/")
                    val show = com.music.spotui.data.preferences.SubscribedPodcastPref
                        .getSubscribedPodcasts(applicationContext)
                        .firstOrNull { it.id == android.net.Uri.decode(id) }
                    if (show == null) emptyList()
                    else {
                        // Return the first YouTube page quickly. Do not wait for all
                        // podcast continuations while the driver is browsing.
                        val stored = carSection({ android.util.Log.w("SpotidroidAuto", "Episode cache unavailable", it) }) {
                            storedTracks("podcast:" + show.id)
                        }
                        val recent = runCatching { com.music.spotui.data.api.FollowingReleaseFeed
                            .cachedEpisodes(applicationContext, listOf(show.id)) }.getOrDefault(emptyList())
                        val cached = (recent + stored).distinctBy { it.url }
                        val episodes = try {
                            kotlinx.coroutines.withTimeoutOrNull(if (cached.isEmpty()) 7_000L else 1_500L) {
                                com.music.spotui.providers.PodcastProvider
                                    .getShowEpisodesFlow(show.id, show.name)
                                    .firstOrNull { it.isNotEmpty() }
                            }
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (_: Exception) { null }
                        registerTracks(parentId, (episodes.orEmpty() + cached).distinctBy { it.url })
                    }
                }

                parentId == NODE_LIKED ->
                    registerTracks(
                        NODE_LIKED,
                        lastSuccess(repository.provideLikedSongs()).orEmpty()
                    )

                parentId == NODE_DOWNLOADS ->
                    registerTracks(
                        NODE_DOWNLOADS,
                        com.music.spotui.data.preferences.getDownloadedSongs(applicationContext),
                    )

                parentId == NODE_PINNED -> {
                    val pinned = com.music.spotui.data.preferences.PinnedLibraryPref.get(applicationContext)
                    libraryEntries { it.spotifyId in pinned }.filter { it.spotifyId in pinned && !it.isPodcast }.map { entry ->
                        val mediaId = when {
                            entry.isPlaylist -> "playlist/${entry.spotifyId}"
                            else -> "album/${android.net.Uri.encode(entry.name)}/${android.net.Uri.encode(entry.artists)}"
                        }
                        folder(mediaId, entry.name, entry.coverUri)
                    }
                }

                parentId == NODE_PLAYLISTS ->
                    autoPlaylists(waitForRemote = true).map {
                        folder(
                            "playlist/${it.spotifyId}",
                            it.name,
                            it.coverUri,
                            mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST,
                            subtitle = it.subtitle,
                        )
                    }

                parentId == NODE_ALBUMS ->
                    libraryEntries { !it.isPlaylist && !it.isPodcast }.filter { !it.isPlaylist && !it.isPodcast }.map {
                        folder(
                            "album/${android.net.Uri.encode(it.name)}/${android.net.Uri.encode(it.artists)}",
                            it.name,
                            it.coverUri,
                            mediaType = MediaMetadata.MEDIA_TYPE_ALBUM,
                            subtitle = it.artists,
                        )
                    }

                parentId == NODE_ARTISTS ->
                    lastSuccess(repository.provideArtists()).orEmpty().map {
                        folder(
                            "artist/${android.net.Uri.encode(it.name)}",
                            it.name,
                            it.coverUri,
                            mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_ARTISTS
                        )
                    }

                parentId == NODE_SONGS ->
                    registerTracks(
                        NODE_SONGS,
                        lastSuccess(repository.provideSongs()).orEmpty()
                    )

                parentId.startsWith("playlist/") -> {
                    val playlistId = parentId.removePrefix("playlist/")
                    val songs = if (playlistId.startsWith("local_pl_")) {
                        com.music.spotui.data.preferences.LocalPlaylistPref.getLocalPlaylist(applicationContext, playlistId)?.songs
                    } else {
                        lastSuccess(repository.providePlaylistSongs(playlistId))
                            .takeUnless { it.isNullOrEmpty() }
                            ?: com.music.spotui.data.preferences.OfflineCollectionsPref.getCollection(applicationContext, playlistId)?.songs
                    }
                    registerTracks(parentId, songs.orEmpty())
                }

                parentId.startsWith("album/") -> {
                    val parts = parentId.removePrefix("album/").split('/')
                    val name = android.net.Uri.decode(parts.getOrElse(0) { "" })
                    val artist = android.net.Uri.decode(parts.getOrElse(1) { "" })
                    registerTracks(
                        parentId,
                        lastSuccess(repository.provideAlbumSongs(name, artist)).orEmpty()
                    )
                }

                parentId.startsWith("artist/") -> {
                    val artistName = android.net.Uri.decode(parentId.removePrefix("artist/"))
                    registerTracks(
                        parentId,
                        lastSuccess(repository.provideArtistSongs(artistName)).orEmpty()
                    )
                }

                else -> emptyList()
            }
        } ?: emptyList()
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (e: Exception) {
        android.util.Log.e("PlaybackService", "Error retrieving children for $parentId", e)
        emptyList()
    }

    private var playlistRefresh: kotlinx.coroutines.Deferred<Boolean>? = null
    private var refreshAccount: String? = null
    private var refreshStarted = 0L

    // Independent of the phone ViewModel and album pagination. Share the work
    // across tab requests; a cancelled browser request must not cancel the refresh.
    @Synchronized private fun refreshPlaylists(account: String): kotlinx.coroutines.Deferred<Boolean> {
        val now = android.os.SystemClock.elapsedRealtime()
        playlistRefresh?.let {
            if (account == refreshAccount && (it.isActive || now - refreshStarted < 30_000L)) return it
        }
        refreshStarted = now
        refreshAccount = account
        return carBrowseScope.async {
            try {
                kotlinx.coroutines.withTimeoutOrNull(25_000L) {
                    SpotifySync.allLibraryPlaylists(applicationContext)
                } ?: return@async false
                if (SpotifySession.spDc(applicationContext) != account) return@async false
                val count = repository.cachedLibraryEntries().orEmpty().count(::isBrowsePlaylist)
                serviceScope.launch {
                    if (SpotifySession.spDc(applicationContext) != account) return@launch
                    mediaSession?.notifyChildrenChanged(NODE_PLAYLISTS, count, null)
                    mediaSession?.notifyChildrenChanged(NODE_HOME, Int.MAX_VALUE, null)
                    mediaSession?.notifyChildrenChanged(NODE_LIBRARY, Int.MAX_VALUE, null)
                }
                true
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                android.util.Log.w("SpotidroidAuto", "Playlist refresh failed", failure)
                false
            }
        }.also { playlistRefresh = it }
    }

    private var offlineRead: kotlinx.coroutines.Deferred<Unit>? = null
    private var offlineAccount: String? = null

    @Synchronized private fun readOfflineOnce(account: String): kotlinx.coroutines.Deferred<Unit> {
        offlineRead?.takeIf { account == offlineAccount }?.let { return it }
        offlineAccount = account
        return carBrowseScope.async {
            val offline = carSection({ android.util.Log.w("SpotidroidAuto", "Offline library unavailable", it) }) {
                repository.storedCarLibrary().filter(::isBrowsePlaylist)
            }
            if (offline.isNotEmpty()) serviceScope.launch {
                if (SpotifySession.spDc(applicationContext) != account) return@launch
                mediaSession?.notifyChildrenChanged(NODE_PLAYLISTS, offline.size, null)
                mediaSession?.notifyChildrenChanged(NODE_HOME, Int.MAX_VALUE, null)
                mediaSession?.notifyChildrenChanged(NODE_LIBRARY, Int.MAX_VALUE, null)
            }
        }.also { offlineRead = it }
    }

    private suspend fun autoPlaylists(waitForRemote: Boolean): List<com.music.spotui.data.entity.LibraryEntry> {
        val account = SpotifySession.spDc(applicationContext)
        LibraryCatalogCache.read(applicationContext)
        val local = repository.cachedLibraryEntries().orEmpty().filter(::isBrowsePlaylist)
        val refresh = account.takeIf { it.isNotBlank() }?.let { refreshPlaylists(it) }
        if (local.isEmpty()) {
            val offline = readOfflineOnce(account)
            if (!waitForRemote) return local
            kotlinx.coroutines.withTimeoutOrNull(4500L) {
                offline.await()
                if (repository.cachedLibraryEntries().orEmpty().none(::isBrowsePlaylist)) refresh?.await()
            }
            return repository.cachedLibraryEntries().orEmpty().filter(::isBrowsePlaylist)
        }
        return local
    }

    private fun storedTracks(key: String) =
        com.music.spotui.data.api.LibraryContentMemory.read(applicationContext, key).orEmpty()

    private suspend fun landingCollections(limit: Int): List<MediaItem> {
        val shows = carSection({ android.util.Log.w("SpotidroidAuto", "Shows unavailable", it) }) {
            com.music.spotui.data.preferences.SubscribedPodcastPref
                .getSubscribedPodcasts(applicationContext).filter { it.id.isNotBlank() }.take(limit)
        }
        val playlists = carSection({ android.util.Log.w("SpotidroidAuto", "Playlists unavailable", it) }) {
            autoPlaylists(waitForRemote = false).take(limit)
        }
        return buildList {
            repeat(limit) { index ->
                playlists.getOrNull(index)?.let {
                    add(folder("playlist/" + it.spotifyId, it.name, it.coverUri,
                        mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST, subtitle = it.subtitle))
                }
                shows.getOrNull(index)?.let {
                    add(folder("podcast/" + android.net.Uri.encode(it.id), it.name,
                        PodcastCover.preferredShowUri(applicationContext, it.id, it.coverUri),
                        mediaType = MediaMetadata.MEDIA_TYPE_PODCAST, subtitle = it.publisher))
                }
            }
        }
    }

    private fun isBrowsePlaylist(entry: com.music.spotui.data.entity.LibraryEntry): Boolean =
        entry.isPlaylist && entry.spotifyId != Api.LIKED_SONGS_ID && entry.spotifyId != Api.DOWNLOADS_ID

    private suspend fun libraryEntries(
        ready: (com.music.spotui.data.entity.LibraryEntry) -> Boolean,
    ): List<com.music.spotui.data.entity.LibraryEntry> =
        lastSuccess(repository.provideLibrary(waitForAudioStartup = false)) { it.any(ready) }.orEmpty()

    /** Return a useful cached emission immediately, or wait briefly for live data. */
    private suspend fun <T> lastSuccess(
        flow: Flow<Response<T>>,
        useful: (T) -> Boolean = { (it as? Collection<*>)?.isNotEmpty() != false },
    ): T? {
        var latest: T? = null
        kotlinx.coroutines.withTimeoutOrNull(6_500L) {
            flow.firstOrNull { response ->
                when (response) {
                    is Response.Success -> {
                        latest = response.data
                        useful(response.data)
                    }
                    is Response.Error -> true
                    else -> false
                }
            }
        }
        return latest
    }

    private fun recentEpisodes(): List<SongsModel> {
        val ids = com.music.spotui.data.preferences.SubscribedPodcastPref
            .getSubscribedPodcasts(applicationContext).map { it.id }
        return com.music.spotui.data.api.FollowingReleaseFeed.cachedEpisodes(applicationContext, ids).take(100)
    }

    private fun currentBrowseTrack(): BrowseTrack? {
        val queue = currentSongState.queue.value
        val index = currentSongState.currentQueueIndex()
        return if (index in queue.indices) BrowseTrack(queue, index) else null
    }

    private fun resumeItem(): MediaItem? = currentBrowseTrack()?.let { track ->
        playable(track.song).also { trackById.put(it.mediaId, track) }
    }

    private fun registerTracks(parentId: String, songs: List<SongsModel>): List<MediaItem> {
        return songs.mapIndexed { index, song ->
            // The same track can appear in a playlist, downloads and search.
            // Keep each browse result attached to its own queue.
            val id = "browse/${android.net.Uri.encode(parentId)}/$index/${song.id}"
            trackById.put(id, BrowseTrack(songs, index))
            playable(song, id)
        }
    }

    private fun folder(
        id: String,
        title: String,
        coverUri: String = "",
        mediaType: Int = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
        subtitle: String = "",
        icon: Int = R.drawable.ic_library_big,
    ): MediaItem {
        val builder = MediaMetadata.Builder()
            .setTitle(title)
            .setSubtitle(subtitle.takeIf { it.isNotBlank() })
            .setIsBrowsable(true)
            .setIsPlayable(false)
            .setMediaType(mediaType)
        // Android Auto controls the final layout. These are presentation hints
        // understood by compatible head units (grid for albums, list for tracks).
        val styles = Bundle().apply {
            putInt(
                MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE,
                MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM
            )
            putInt(
                MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE,
                MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
            )
        }
        builder.setExtras(styles)
        builder.setArtworkUri(com.music.spotui.util.ArtworkContentProvider.browseArtworkUri(applicationContext, coverUri)
            ?: android.net.Uri.parse("android.resource://$packageName/$icon"))
        return MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(builder.build())
            .build().also { folderById.put(id, it) }
    }

    private fun playable(song: SongsModel, mediaId: String = "song/${song.id}"): MediaItem {
        val builder = MediaMetadata.Builder()
            .setTitle(song.title)
            .setArtist(song.singer)
            .setAlbumTitle(song.album)
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setMediaType(
                if (com.music.spotui.data.preferences.PodcastResumeStore.isEpisode(song.url))
                    MediaMetadata.MEDIA_TYPE_PODCAST_EPISODE
                else MediaMetadata.MEDIA_TYPE_MUSIC
            )
        builder.setArtworkUri(com.music.spotui.util.ArtworkContentProvider.browseArtworkUri(applicationContext, song.coverUri))
        return MediaItem.Builder()
            .setMediaId(mediaId)
            .setMediaMetadata(builder.build())
            .build()
    }

    private fun <T> future(block: suspend () -> T): ListenableFuture<T> {
        val f = SettableFuture.create<T>()
        // Android Auto calls its legacy browser synchronously on the service's
        // main thread. Keeping browse/database/network work off Main is essential.
        val job = carBrowseScope.launch {
            try {
                f.set(block())
            } catch (e: kotlinx.coroutines.CancellationException) {
                f.cancel(false)
            } catch (e: Exception) {
                android.util.Log.e("SpotidroidAuto", "Library browse failed", e)
                f.setException(e)
            }
        }
        job.invokeOnCompletion { if (!f.isDone) f.cancel(false) }
        f.addListener({ if (f.isCancelled) job.cancel() }, com.google.common.util.concurrent.MoreExecutors.directExecutor())
        return f
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || !ManualPlaybackRun.opened || closing) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        initializeSession()
        startedForPlayback = true
        PlaybackLifecycleDiagnostics.record(this, "service_start action=${intent?.action} flags=$flags")
        // Buttons are explicit PendingIntents to this existing service, not implicit
        // media broadcasts which HyperOS may defer when the UI is backgrounded.
        when (intent?.action) {
            ACTION_NOTIFICATION_TOGGLE -> {
                SongPlayer.togglePlay()
                scheduleMediaNotificationRefresh()
                return START_NOT_STICKY
            }
            ACTION_NOTIFICATION_PREVIOUS -> {
                SongPlayer.previous(applicationContext)
                scheduleMediaNotificationRefresh()
                return START_NOT_STICKY
            }
            ACTION_NOTIFICATION_NEXT -> {
                SongPlayer.next(applicationContext)
                scheduleMediaNotificationRefresh()
                return START_NOT_STICKY
            }
            ACTION_NOTIFICATION_CLOSE -> {
                taskRemovalCheckJob?.cancel()
                SpotifyWebPlayer.pause()
                SongPlayer.stop()
                currentSongState.updatePlayingState(false)
                (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                    .cancel(PLAYBACK_NOTIFICATION_ID)
                startedForPlayback = false
                pauseAllPlayersAndStopSelf()
                return START_NOT_STICKY
            }
        }
        super.onStartCommand(intent, flags, startId)
        return START_NOT_STICKY
    }

    override fun onTrimMemory(level: Int) {
        // Log memory pressure without touching the audio player or its media
        // session: an Activity stop must never dispose the playback engine.
        PlaybackLifecycleDiagnostics.record(this, "service_trim_memory level=$level " +
            "playing=${SongPlayer.isPlaying()} preparing=${SongPlayer.isPreparingTrack()}")
        // Search results and decoded artwork can be rebuilt; active song/player
        // and its queue must never be evicted when another app needs RAM.
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            searchCache.evictAll()
            PlaybackArtwork.releaseMemoryCache()
        }
        super.onTrimMemory(level)
    }

    private fun hasSpotidroidTaskInRecents(): Boolean? = runCatching {
        val manager = getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        manager.appTasks.any { task ->
            val info = task.taskInfo
            info?.baseActivity?.packageName == packageName ||
                info?.topActivity?.packageName == packageName ||
                info?.baseIntent?.component?.packageName == packageName
        }
    }.onFailure {
        android.util.Log.w("SpotidroidLifecycle", "Unable to inspect app tasks", it)
    }.getOrNull()

    private fun saveLivePlaybackCheckpoint() {
        if(com.music.spotui.sync.CloudPlayback.remotePlaying()!=null) {
            com.music.spotui.data.preferences.PodcastResumeStore.flush(applicationContext)
            return
        }
        // The Activity may disappear while the service remains owner of the
        // session. Write just the position; never touch playWhenReady or a player.
        val pos = SongPlayer.getCurrentPosition()
        if (pos > 0L && currentSongState.songUrl.value.isNotBlank()) {
            com.music.spotui.data.preferences.saveLastPosition(applicationContext, pos)
        }
        com.music.spotui.data.preferences.PodcastResumeStore.flush(applicationContext)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!initialized || closing) return
        taskRemovalCheckJob?.cancel()
        val generation = ManualPlaybackRun.foregroundGeneration
        val initiallyPresent = hasSpotidroidTaskInRecents()
        taskRemovalCheckJob = serviceScope.launch {
            // HyperOS can report a task-removal callback during a Recents reparenting.
            // Give the system's task list a chance to settle before treating it as a dismissal.
            kotlinx.coroutines.delay(if (initiallyPresent == false) 180L else 650L)
            if (ManualPlaybackRun.foregroundGeneration != generation ||
                hasSpotidroidTaskInRecents() == true) return@launch
            stopAfterTaskDismissal()
        }
    }

    private fun stopAfterTaskDismissal() {
        if (closing) return
        closing = true
        saveLivePlaybackCheckpoint()
        ManualPlaybackRun.close()
        (application as com.music.spotui.MyApplication).activityHidden()
        com.music.spotui.ui.screens.PodcastVideoSession.stop()
        SpotifyWebPlayer.pause()
        SongPlayer.stop()
        SongPlayer.cancelWorkAfterTaskDismissal()
        com.music.spotui.data.api.FollowingReleaseFeed.stopRefresh()
        currentSongState.updatePlayingState(false)
        PlaybackLifecycleDiagnostics.record(this, "task_removed stopped_by_user")
        // stopSelf does not destroy a service still bound by Android Auto.
        // Keep its browser usable, but discard the decoder source and play intent.
        startedForPlayback = false
        syncSessionPlayer()
        SongPlayer.exoPlayer?.let { base ->
            base.playWhenReady = false
            base.clearMediaItems()
            currentBrowseTrack()?.let { track ->
                val saved = com.music.spotui.data.preferences.loadLastPlayback(applicationContext)
                val position = saved?.takeIf { it.first.url == track.song.url }?.second ?: 0L
                SongPlayer.setRestorePoint(track.song.url, position)
                base.setMediaItem(playable(track.song).buildUpon()
                    .setUri("spotidroid-resume://item/" + track.song.id).build(), position)
            }
        }
        SpotifyWebPlayer.release()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        ownsPlaybackForeground = false
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(PLAYBACK_NOTIFICATION_ID)
        closing = false
        stopSelf()
    }

    override fun onDestroy() {
        if (!initialized) {
            serviceScope.cancel()
            carBrowseScope.cancel()
            super.onDestroy()
            return
        }
        saveLivePlaybackCheckpoint()
        PlaybackLifecycleDiagnostics.record(this, "service_destroy " +
            "fgs=${isPlaybackOngoing()} playing=${SongPlayer.isPlaying()} " +
            "preparing=${SongPlayer.isPreparingTrack()} crossfade=${SongPlayer.isCrossfadeActive()}")
        android.util.Log.w("SpotidroidTransition", "PlaybackService onDestroy, " +
            "state=${SongPlayer.exoPlayer?.playbackState} " +
            "isPlaying=${SongPlayer.isPlaying()} crossfade=${SongPlayer.isCrossfadeActive()}")
        notificationRefreshJob?.cancel()
        taskRemovalCheckJob?.cancel()
        if (ownsPlaybackForeground) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            ownsPlaybackForeground = false
        }
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .cancel(PLAYBACK_NOTIFICATION_ID)
        serviceScope.cancel()
        carBrowseScope.cancel()
        runCatching { unregisterReceiver(mediaControlReceiver) }
        SongPlayer.exoPlayer?.removeListener(playerListener)
        SongPlayer.onPlayerCreated = null
        SongPlayer.onPlayerSwapped = null
        SongPlayer.onPlaybackIntentChanged = null
        SpotifyWebPlayer.onStateChanged = null
        webPlayer?.release()
        webPlayer = null
        searchCache.evictAll()
        trackById.evictAll()
        folderById.evictAll()
        mediaSession?.release()
        mediaSession = null
        SongPlayer.release() // release AudioTrack, decoders and timers on service stop
        com.music.spotui.sync.GoogleDeviceSync.onPlaybackActivityChanged()
        super.onDestroy()
    }
}
