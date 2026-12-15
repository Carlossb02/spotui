package com.music.spotui.data.preferences

import android.content.Context
import com.music.spotui.data.entity.LyricLine
import com.music.spotui.data.entity.Lyrics
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.ensureActive

internal fun containsLyricPhrase(text: String, phrase: String): Boolean =
    (" " + com.music.spotui.lyrics.LyricsMatcher.normalize(text) + " ").contains(" $phrase ")

private const val PREF_NAME = "LyricsCache"

/**
 * Persistent disk cache for resolved lyrics. Keyed by the same
 * versioned recording identity used by the in-memory cache in LyricsApi.
 *
 * Only successful [Lyrics] results are persisted — misses are never written so
 * a transient network failure doesn't poison the disk cache and retries happen
 * naturally on the next launch.
 *
 * Lyrics are static content and never expire.
 */
object LyricsCachePref {

    private val phraseCache by lazy { android.util.LruCache<String, Pair<String, String>>(128) }

    // Only search completed lyrics. Keep the scan cancellable and off the UI thread.
    internal suspend fun matchingTracks(context: Context, phrase: String): Set<String> {
        val ids = linkedSetOf<String>()
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val token = phrase.split(" ").maxByOrNull { it.length }.orEmpty()
        for ((key, raw) in prefs.all) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (!key.startsWith("lyrics-v4|") || raw !is String) continue
            val id = key.substringAfterLast("|")
            if (id.length != 22) continue
            // A cheap longest-word check avoids decoding the entire library per keystroke.
            if (token.all { it in 'a'..'z' } && !raw.contains(token, true) && raw.all { it.code < 128 }) continue
            val normalized = synchronized(phraseCache) { phraseCache[key]?.takeIf { it.first === raw }?.second }
                ?: run {
                    val lines = get(context, key)?.lines ?: return@run ""
                    val text = " " + com.music.spotui.lyrics.LyricsMatcher.normalize(lines.joinToString(" ") { it.text }) + " "
                    synchronized(phraseCache) { phraseCache.put(key, raw to text) }
                    text
                }
            if (normalized.contains(" $phrase ")) ids += id
            if (ids.size >= 8) break
        }
        return ids
    }

    fun get(context: Context, key: String): Lyrics? {
        val json = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(key, null) ?: return null
        return runCatching {
            val o = JSONObject(json)
            val synced = o.getBoolean("synced")
            val arr = o.getJSONArray("lines")
            val lines = ArrayList<LyricLine>(arr.length())
            for (i in 0 until arr.length()) {
                val lo = arr.getJSONObject(i)
                lines.add(LyricLine(timeMs = lo.getLong("t"), text = lo.getString("x")))
            }
            Lyrics(lines = lines, synced = synced)
        }.getOrNull()
    }

    fun put(context: Context, key: String, lyrics: Lyrics) {
        if (lyrics.isEmpty) return
        val o = JSONObject().apply {
            put("synced", lyrics.synced)
            put("cachedAt", System.currentTimeMillis())
            put("lines", JSONArray().apply {
                for (l in lyrics.lines) {
                    put(JSONObject().apply {
                        put("t", l.timeMs)
                        put("x", l.text)
                    })
                }
            })
        }
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
            .putString(key, o.toString())
            .apply()
    }

    fun remove(context: Context, key: String) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
            .remove(key)
            .apply()
    }

    fun removeMatchingPrefix(context: Context, prefix: String) {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val keys = prefs.all.keys.filter { it.startsWith(prefix) }
        if (keys.isNotEmpty()) prefs.edit().apply {
            keys.forEach { remove(it) }
        }.apply()
    }

    /** Number of entries in the disk cache (for debugging / settings). */
    fun size(context: Context): Int =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).all.size
}
