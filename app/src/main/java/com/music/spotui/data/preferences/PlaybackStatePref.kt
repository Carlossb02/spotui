package com.music.spotui.data.preferences

import android.content.Context
import com.music.spotui.data.entity.SongsModel
import com.music.spotui.di.RepeatMode
import org.json.JSONArray
import org.json.JSONObject

// Persists the last playing track + position so a fresh app launch can restore
// the session (mini player shows the track, play resumes where it stopped).

private const val PREF = "PlaybackState"
private const val KEY_SONG = "song"
private const val KEY_POSITION = "positionMs"
private const val KEY_QUEUE = "queue"
private const val KEY_REPEAT_MODE = "repeat_mode"
private const val KEY_SHUFFLE = "shuffle_enabled"

private fun songToJson(song: SongsModel): JSONObject {
    return JSONObject().apply {
        put("id", song.id)
        put("title", song.title)
        put("album", song.album)
        put("artistIds", song.artistIds)
        put("description", song.description)
        put("releaseDate", song.releaseDate)
        put("singer", song.singer)
        put("coverUri", song.coverUri)
        put("url", song.url)
        put("spotifyTrackId", song.spotifyTrackId)
        put("isLocalSpotifyTrack", song.isLocalSpotifyTrack)
        put("explicit", song.explicit)
        put("durationMs", song.durationMs)
    }
}

private fun jsonToSong(o: JSONObject): SongsModel {
    return SongsModel(
        id = o.optInt("id", -1),
        title = o.optString("title"),
        album = o.optString("album"),
        artistIds = o.optString("artistIds"),
        description = o.optString("description"),
        releaseDate = o.optString("releaseDate"),
        singer = o.optString("singer"),
        coverUri = o.optString("coverUri"),
        url = o.optString("url"),
        spotifyTrackId = o.optString("spotifyTrackId"),
        isLocalSpotifyTrack = o.optBoolean("isLocalSpotifyTrack", false),
        explicit = o.optBoolean("explicit", false),
        durationMs = o.optInt("durationMs", 0),
    )
}

/** Saves the track (resets the stored position when the track changed). */
fun saveLastPlayback(context: Context, song: SongsModel) {
    if (song.title.isBlank() || song.url.isBlank()) return
    val p = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
    val prevId = runCatching { p.getString(KEY_SONG, null)?.let { JSONObject(it).optInt("id", -1) } }
        .getOrNull() ?: -1
    val json = songToJson(song)
    p.edit().apply {
        putString(KEY_SONG, json.toString())
        if (prevId != song.id) putLong(KEY_POSITION, 0L)
    }.apply()
}

/** Updates just the position of the stored track (called periodically). */
fun saveLastPosition(context: Context, positionMs: Long, updatedAt: Long? = null, owner: String? = null) {
    if (positionMs < 0) return
    val editor = context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putLong(KEY_POSITION, positionMs)
    if (updatedAt != null) editor.putLong("activity_at", updatedAt).putString("activity_owner", owner.orEmpty())
    else if (!com.music.spotui.sync.CloudPlayback.applyingRemote()) {
        editor.putLong("activity_at", com.music.spotui.sync.CloudPlayback.checkpointNow())
            .putString("activity_owner", com.music.spotui.sync.GoogleDeviceSync.localDeviceId())
    }
    editor.apply()
}

internal fun lastPlaybackActivity(context: Context) = context.getSharedPreferences(PREF, 0).getLong("activity_at", 0)
internal fun lastPlaybackOwner(context: Context) = context.getSharedPreferences(PREF, 0).getString("activity_owner", "").orEmpty()
internal fun markPlaybackActivity(context: Context) {
    context.getSharedPreferences(PREF, 0).edit().putLong("activity_at", com.music.spotui.sync.CloudPlayback.checkpointNow())
        .putString("activity_owner", com.music.spotui.sync.GoogleDeviceSync.localDeviceId()).apply()
}

/** The last track and position, or null if nothing was ever played. */
fun loadLastPlayback(context: Context): Pair<SongsModel, Long>? {
    val p = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
    val raw = p.getString(KEY_SONG, null) ?: return null
    return runCatching {
        val o = JSONObject(raw)
        val song = jsonToSong(o)
        if (song.title.isBlank() || song.url.isBlank()) null
        else song to p.getLong(KEY_POSITION, 0L)
    }.getOrNull()
}

/** Saves the current playback queue. */
fun saveLastQueue(context: Context, queue: List<SongsModel>, originalOrder: List<SongsModel> = queue, manualIndices: Set<Int> = emptySet(), cursor: Int = 0, originalIndices: List<Int> = emptyList()) {
    val p = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
    val array = JSONArray()
    for (song in queue) {
        if (song.title.isNotBlank() && song.url.isNotBlank()) {
            array.put(songToJson(song))
        }
    }
    val original = JSONArray()
    originalOrder.filter { it.title.isNotBlank() && it.url.isNotBlank() }
        .forEach { original.put(songToJson(it)) }
    p.edit().putString(KEY_QUEUE, array.toString())
        .putString("original_queue", original.toString())
        .putString("manual_queue_indices", manualIndices.sorted().joinToString(","))
        .putLong("queue_cursor", cursor.toLong())
        .putString("original_queue_indices", originalIndices.joinToString(",")).apply()
}

/** Loads the last saved playback queue. */
fun loadLastQueue(context: Context): List<SongsModel> = loadQueue(context, KEY_QUEUE)

fun loadOriginalQueue(context: Context): List<SongsModel> =
    loadQueue(context, "original_queue").ifEmpty { loadLastQueue(context) }

private val parsedQueueMemory = java.util.concurrent.ConcurrentHashMap<String, Pair<String, List<SongsModel>>>()
private fun loadQueue(context: Context, key: String): List<SongsModel> {
    val p = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
    val raw = p.getString(key, null) ?: return emptyList()
    parsedQueueMemory[key]?.takeIf { it.first == raw }?.let { return it.second }
    return runCatching {
        val array = JSONArray(raw)
        val list = mutableListOf<SongsModel>()
        for (i in 0 until array.length()) {
            val o = array.getJSONObject(i)
            val song = jsonToSong(o)
            if (song.title.isNotBlank() && song.url.isNotBlank()) {
                list.add(song)
            }
        }
        list.toList().also { parsedQueueMemory[key] = raw to it }
    }.getOrNull() ?: emptyList()
}

/** Persists the current repeat mode. */
fun saveRepeatMode(context: Context, mode: RepeatMode) {
    context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        .edit().putString(KEY_REPEAT_MODE, mode.name).apply()
}

/** Loads the persisted repeat mode, defaulting to [RepeatMode.OFF]. */
fun loadRepeatMode(context: Context): RepeatMode {
    val raw = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        .getString(KEY_REPEAT_MODE, null)
    return runCatching { RepeatMode.valueOf(raw!!) }.getOrNull() ?: RepeatMode.OFF
}


/** Shuffle is a user preference, not a temporary queue flag. */
fun saveShuffleEnabled(context: Context, enabled: Boolean) {
    context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        .edit().putBoolean(KEY_SHUFFLE, enabled).apply()
}

/** Preserve shuffle ON/OFF across restarts and service recreation. */
fun loadShuffleEnabled(context: Context): Boolean =
    context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        .getBoolean(KEY_SHUFFLE, false)

fun savePlaybackSource(context: Context, name: String) {
    context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        .edit().putString("source_name", name).apply()
}

fun loadPlaybackSource(context: Context): String =
    context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString("source_name", "").orEmpty()

/** Occurrence positions in the persisted flattened queue, never Spotify track IDs. */
fun loadManualQueueIndices(context: Context): Set<Int> =
    context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString("manual_queue_indices", "").orEmpty()
        .split(',').mapNotNull { it.toIntOrNull()?.takeIf { index -> index >= 0 } }.toSet()

fun loadLastQueueIndex(context: Context, queue: List<SongsModel>, songId: Int): Int {
    val cursor = context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getLong("queue_cursor", 0L).toInt()
    return cursor.takeIf { queue.getOrNull(it)?.id == songId }
        ?: queue.indexOfFirst { it.id == songId }.coerceAtLeast(0)
}

fun loadOriginalQueueIndices(context: Context): List<Int> =
    context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString("original_queue_indices", "").orEmpty()
        .split(',').mapNotNull { it.toIntOrNull()?.takeIf { index -> index >= 0 } }

fun saveLastQueueCursor(context: Context, cursor: Int) {
    context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putLong("queue_cursor", cursor.toLong()).apply()
}

internal fun savedPlaybackCursor(context: Context): Int =
    context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getLong("queue_cursor", -1L).toInt()
