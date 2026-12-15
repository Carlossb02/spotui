package com.music.spotui.ui.screens

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import com.music.spotui.data.preferences.*
import kotlinx.coroutines.*
import org.json.JSONArray
import java.io.File

internal fun isWrappedList(id: String) = id.matches(Regex("wrapped_[0-9]{4}_[a-f0-9]{32}"))

internal suspend fun cacheWrappedMix(context: android.content.Context, mix: WrappedMix, year: Int) =
    withContext(Dispatchers.IO) {
        val key = java.util.UUID.nameUUIDFromBytes(mix.name.toByteArray()).toString().replace("-", "")
        val id = "wrapped_" + year + "_$key"
        val rows = JSONArray()
        mix.tracks.forEach { rows.put(DownloadRestorePref.encodeSong(it)) }
        rows.getJSONObject(0).put("wrappedArtwork", mix.artwork)
        val file = android.util.AtomicFile(File(context.cacheDir, id))
        val stream = file.startWrite()
        try {
            stream.write(rows.toString().toByteArray())
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
        id
    }

internal suspend fun readWrappedMix(context: android.content.Context, id: String, name: String) =
    withContext(Dispatchers.IO) {
        require(isWrappedList(id))
        runCatching {
            val rows = JSONArray(android.util.AtomicFile(File(context.cacheDir, id)).readFully().decodeToString())
            WrappedMix(name, (0 until rows.length()).mapNotNull { DownloadRestorePref.decodeSong(rows.getJSONObject(it)) },
                rows.optJSONObject(0)?.optString("wrappedArtwork").orEmpty())
        }.getOrNull()?.takeIf { it.tracks.isNotEmpty() }
    }

@Composable
internal fun WrappedSave(mix: WrappedMix, year: Int) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var saved by remember(mix) { mutableStateOf<Boolean?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    val mixKey = "$year|${mix.name}"
    val prefs = remember { context.getSharedPreferences("wrapped_added", 0) }
    suspend fun exists() = withContext(Dispatchers.IO) {
        val id = prefs.getString(mixKey, null) ?: return@withContext false
        LocalPlaylistPref.getLocalPlaylist(context, id) != null
    }
    LaunchedEffect(mix) { saved = exists() }
    com.music.spotui.ui.components.LibrarySaveIcon(saved == true, saved == false && !busy) {
        if (busy) return@LibrarySaveIcon
        busy = true
        error = false
        scope.launch {
            try {
                if (!exists()) withContext(Dispatchers.IO) {
                    val playlist = LocalPlaylistPref.createPlaylistWithSongs(context, mix.name, mix.tracks)
                    prefs.edit().putString(mixKey, playlist.id).apply()
                    com.music.spotui.data.api.Api.HomeCache.library = null
                }
                saved = true
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { error = true }
            finally { busy = false }
        }
    }
    LaunchedEffect(error) {
        if (error) android.widget.Toast.makeText(context, "No se pudo guardar la lista", android.widget.Toast.LENGTH_SHORT).show()
    }
}
