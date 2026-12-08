package com.music.spotui

import android.content.ComponentName
import android.graphics.Bitmap
import android.media.browse.MediaBrowser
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
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CarLibraryInstrumentedTest {
    @Test
    fun legacyBrowserLoadsPlaylistsAndFollowedShowsWithReadableArtwork() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val cover = File(context.filesDir, "downloads/car_fixture_cover.jpg")
        cover.parentFile?.mkdirs()
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        cover.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it) }
        bitmap.recycle()
        val song = SongsModel(197900, "Tema de prueba", "", "Artista",
            Uri.fromFile(cover).toString(), "yt_local:abcdefghijk")
        val playlist = LocalPlaylistPref.createPlaylist(context, "Lista de prueba", song)
        val show = PodcastModel("MPRE_AUTO_TEST", "Pódcast de prueba", "Autor", Uri.fromFile(cover).toString())
        val subscriptions = SubscribedPodcastPref.getSubscribedPodcasts(context)
        SubscribedPodcastPref.saveSubscribedPodcasts(context, subscriptions + show)
        val connected = CompletableFuture<Unit>()
        lateinit var browser: MediaBrowser
        try {
            instrumentation.runOnMainSync {
                ManualPlaybackRun.show()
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
        } finally {
            instrumentation.runOnMainSync {
                browser.disconnect()
                ManualPlaybackRun.close()
            }
            LocalPlaylistPref.deletePlaylist(context, playlist.id)
            SubscribedPodcastPref.saveSubscribedPodcasts(context, subscriptions)
            cover.delete()
        }
    }
}
