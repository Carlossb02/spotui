package com.music.spotui.ui.screens

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.*
import com.bumptech.glide.integration.compose.*
import com.music.spotui.data.preferences.*
import com.music.spotui.di.SongPlayer
import com.music.spotui.ui.viewmodel.PlayerViewModel
import kotlinx.coroutines.*

@OptIn(ExperimentalGlideComposeApi::class)
@Composable
internal fun WrappedPlaylist(mix: WrappedMix, year: Int, player: PlayerViewModel, close: () -> Unit) {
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
    fun play(index: Int) {
        val song = mix.tracks[index]
        player.updateQueue(mix.tracks, sourceName = mix.name)
        player.updateSongState(song.coverUri, song.title, song.singer, true, song.id, index, song.album)
        SongPlayer.playSong(song.url, context, "song/${song.id}")
        close()
    }
    Dialog(close, DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(Color(0xFF101010)), contentAlignment = Alignment.TopCenter) {
            LazyColumn(Modifier.widthIn(max = 760.dp).fillMaxSize().safeDrawingPadding(),
                contentPadding = PaddingValues(bottom = 48.dp)) {
                item {
                    Column(Modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(Color(0xFF48358C), Color(0xFF101010)))).padding(16.dp)) {
                        IconButton(close) { Icon(Icons.Default.ArrowBack, "Volver", tint = Color.White) }
                        Box(Modifier.align(Alignment.CenterHorizontally).size(174.dp)
                            .background(Brush.linearGradient(listOf(Color(0xFFAF99FF), Color(0xFFFDCC9C), Color(0xFF86F6DA))), RoundedCornerShape(10.dp)),
                            contentAlignment = Alignment.Center) {
                            Text("Wrapped\n$year",
                                color = Color.Black, fontSize = 31.sp, lineHeight = 32.sp, fontWeight = FontWeight.Black)
                        }
                        Text(mix.name, color = Color.White, fontWeight = FontWeight.Black, fontSize = 26.sp,
                            modifier = Modifier.padding(vertical = 12.dp))
                        Text("Spotidroid · ${mix.tracks.size} ${if (mix.tracks.size == 1) "canción" else "canciones"}", color = Color.LightGray)
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            TextButton(enabled = saved == false && !busy, onClick = {
                                if (busy) return@TextButton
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
                            }) {
                                val color = if (saved == true) Color(0xFF1ED760) else Color.White
                                Icon(if (saved == true) Icons.Default.CheckCircle else Icons.Default.AddCircle, null, tint = color)
                                Text(if (saved == true) " Añadida" else " Añadir a tu biblioteca", color = color)
                            }
                            Spacer(Modifier.weight(1f))
                            FilledIconButton({ play(0) }, colors = IconButtonDefaults.filledIconButtonColors(containerColor = Color(0xFF1ED760))) {
                                Icon(Icons.Default.PlayArrow, "Reproducir", tint = Color.Black)
                            }
                        }
                        if (error) Text("No se pudo guardar la lista. Vuelve a intentarlo.", color = Color.White)
                    }
                }
                itemsIndexed(mix.tracks) { i, song ->
                    Row(Modifier.fillMaxWidth().clickable { play(i) }.padding(horizontal = 16.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        GlideImage(song.coverUri, null, Modifier.size(50.dp))
                        Column(Modifier.weight(1f)) {
                            Text(song.title, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(song.singer, color = Color.LightGray, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}
