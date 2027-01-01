package com.music.spotui

import android.content.ComponentName
import android.app.Notification
import android.app.NotificationManager
import android.graphics.Bitmap
import android.media.browse.MediaBrowser
import android.media.MediaMetadata
import android.media.session.MediaController
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.music.spotui.data.entity.PodcastModel
import com.music.spotui.data.entity.SongsModel
import com.music.spotui.data.preferences.LocalPlaylistPref
import com.music.spotui.data.preferences.SubscribedPodcastPref
import com.music.spotui.ui.notification.ManualPlaybackRun
import com.music.spotui.ui.notification.PlaybackService
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CarLibraryInstrumentedTest {
    @Test
    fun coldLegacyBrowserResumesWithoutOpeningPhoneAndLoadsListsAndShows() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val cover = File(context.filesDir, "downloads/car_fixture_cover.jpg")
        cover.parentFile?.mkdirs()
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        cover.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it) }
        bitmap.recycle()
        val audio = File(context.cacheDir, "car_fixture.wav")
        val pcmSize = 16000 * 2 * 15
        audio.writeBytes(ByteBuffer.allocate(44 + pcmSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()).putInt(36 + pcmSize).put("WAVEfmt ".toByteArray())
            putInt(16).putShort(1).putShort(1).putInt(16000).putInt(32000).putShort(2).putShort(16)
            put("data".toByteArray()).putInt(pcmSize)
        }.array())
        val song = SongsModel(197900, "Tema de prueba", "", "Artista",
            Uri.fromFile(cover).toString(), Uri.fromFile(audio).toString())
        val playlist = LocalPlaylistPref.createPlaylist(context, "Lista de prueba", song)
        val show = PodcastModel("MPRE_AUTO_TEST", "Pódcast de prueba", "Autor", Uri.fromFile(cover).toString())
        val subscriptions = SubscribedPodcastPref.getSubscribedPodcasts(context)
        SubscribedPodcastPref.saveSubscribedPodcasts(context, subscriptions + show)
        // Run in a fresh test process. No Activity or phone initialization.
        com.music.spotui.data.preferences.saveLastPlayback(context, song)
        com.music.spotui.data.preferences.saveLastQueue(context, listOf(song))
        val connected = CompletableFuture<Unit>()
        lateinit var browser: MediaBrowser
        var controller: MediaController? = null
        try {
            instrumentation.runOnMainSync {
                ManualPlaybackRun.close()
                browser = MediaBrowser(context, ComponentName(context, PlaybackService::class.java),
                    object : MediaBrowser.ConnectionCallback() {
                        override fun onConnected() { connected.complete(Unit) }
                        override fun onConnectionFailed() {
                            connected.completeExceptionally(IllegalStateException("MediaBrowser connection failed"))
                        }
                    }, null)
                browser.connect()
            }
            connected.get(15, TimeUnit.SECONDS)

            fun children(id: String): List<MediaBrowser.MediaItem> {
                val result = CompletableFuture<List<MediaBrowser.MediaItem>>()
                instrumentation.runOnMainSync {
                    browser.subscribe(id, object : MediaBrowser.SubscriptionCallback() {
                        override fun onChildrenLoaded(parentId: String, children: MutableList<MediaBrowser.MediaItem>) {
                            result.complete(children)
                        }
                        override fun onError(parentId: String) {
                            result.completeExceptionally(IllegalStateException("Cannot browse $parentId"))
                        }
                    })
                }
                return result.get(15, TimeUnit.SECONDS)
            }

            val tabs = children(browser.root)
            assertTrue(tabs.all { it.isBrowsable && it.description.iconUri != null })
            assertTrue(tabs.any { it.mediaId == "playlists" })
            assertTrue(tabs.any { it.mediaId == "auto_podcasts" })
            assertEquals(song.title, children("auto_home").first().description.title.toString())
            assertTrue(children("auto_library").any { it.mediaId == "playlist/" + playlist.id })
            assertTrue(children("auto_library").any { it.description.title.toString() == show.name })
            assertTrue(!ManualPlaybackRun.opened && !ManualPlaybackRun.visible)
            val list = children("playlists").first { it.mediaId == "playlist/${playlist.id}" }
            val track = children(requireNotNull(list.mediaId)).single()
            assertTrue(track.isPlayable)
            assertEquals(song.title, track.description.title.toString())
            val podcast = children("auto_podcasts").first { it.description.title.toString() == show.name }
            assertTrue(podcast.isBrowsable)
            for (item in listOf(track, podcast)) {
                val uri = requireNotNull(item.description.iconUri)
                assertEquals("content", uri.scheme)
                assertTrue(context.contentResolver.openInputStream(uri)?.use { it.read() >= 0 } == true)
            }

            instrumentation.runOnMainSync {
                controller = MediaController(context, browser.sessionToken).also {
                    assertEquals(song.title, it.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE))
                    assertTrue(it.playbackState?.state != android.media.session.PlaybackState.STATE_PLAYING)
                    it.transportControls.playFromMediaId(requireNotNull(track.mediaId), null)
                }
            }
            val notifications = requireNotNull(context.getSystemService(NotificationManager::class.java))
            val deadline = android.os.SystemClock.elapsedRealtime() + 10_000
            var sessionHasCover = false
            var notificationHasCover = false
            while (android.os.SystemClock.elapsedRealtime() < deadline) {
                instrumentation.runOnMainSync {
                    val metadata = controller?.metadata
                    sessionHasCover = metadata != null && metadata.getString(MediaMetadata.METADATA_KEY_TITLE) == song.title &&
                        listOf(MediaMetadata.METADATA_KEY_ART, MediaMetadata.METADATA_KEY_ALBUM_ART,
                            MediaMetadata.METADATA_KEY_DISPLAY_ICON).any { metadata.getBitmap(it) != null }
                    notificationHasCover = notifications.activeNotifications.any {
                        it.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == song.title &&
                            it.notification.getLargeIcon() != null
                    }
                }
                if (sessionHasCover && notificationHasCover) break
                Thread.sleep(100)
            }
            assertTrue("Android Auto's platform session has artwork bytes", sessionHasCover)
            assertTrue("The own Android media notification has a large icon", notificationHasCover)
        } finally {
            instrumentation.runOnMainSync {
                controller?.transportControls?.pause()
                browser.disconnect()
                ManualPlaybackRun.close()
            }
            LocalPlaylistPref.deletePlaylist(context, playlist.id)
            SubscribedPodcastPref.saveSubscribedPodcasts(context, subscriptions)
            cover.delete()
            audio.delete()
        }
    }
}
