package com.music.spotui.providers

import com.music.spotui.util.ExpiringLruCache
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser

/** Only queried for an open show missing summaries. Never match episodes by title. */
internal object PodcastDescriptions {
    private val cache = ExpiringLruCache<String, Map<String, String>>(24, 30 * 60_000L)
    private val gate = Mutex()

    internal fun feedKey(channel: String?, playlist: String?): String? = when {
        playlist != null && playlist.matches(Regex("PL[A-Za-z0-9_-]{10,60}")) -> "playlist_id=" + playlist
        channel != null && channel.matches(Regex("UC[A-Za-z0-9_-]{22}")) -> "channel_id=" + channel
        else -> null
    }

    suspend fun load(showId: String): Map<String, String> = withContext(Dispatchers.IO) {
        val src = SpanishPodcastChart.find(showId)?.source
        val playlist = src?.playlistId ?: showId.removePrefix("yt_podcast:").removePrefix("MPSP")
        val key = feedKey(src?.channelId, playlist) ?: return@withContext emptyMap()
        gate.withLock {
            cache.get(key)?.let { return@withLock it }
            // Cosmetic metadata never competes with a foreground lookup or recovery probe.
            if (com.music.spotui.di.SongPlayer.deferCatalogSearch()) return@withLock emptyMap()
            val connection = URL("https://www.youtube.com/feeds/videos.xml?" + key).openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = 2500
                connection.readTimeout = 3500
                if (connection.responseCode != 200) return@withLock emptyMap<String, String>().also { cache.put(key, it) }
                val entries = mutableMapOf<String, String>()
                connection.inputStream.buffered().use { stream ->
                    val xml = android.util.Xml.newPullParser()
                    xml.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
                    xml.setInput(stream, "UTF-8")
                    var id = ""
                    while (xml.next() != XmlPullParser.END_DOCUMENT) {
                        if (xml.eventType != XmlPullParser.START_TAG) continue
                        when (xml.name) {
                            "entry" -> id = ""
                            "videoId" -> id = xml.nextText()
                            "description" -> if (id.isNotBlank()) entries[id] = xml.nextText().take(5000)
                        }
                    }
                }
                cache.put(key, entries)
                entries
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyMap()
            } finally {
                connection.disconnect()
            }
        }
    }
}
