package com.music.spotui.ui.screens

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.navigation.compose.hiltViewModel
import com.bumptech.glide.integration.compose.ExperimentalGlideComposeApi
import com.bumptech.glide.integration.compose.GlideImage
import com.music.spotui.data.preferences.*
import com.music.spotui.di.SongPlayer
import com.music.spotui.ui.viewmodel.PlayerViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Year

@OptIn(ExperimentalFoundationApi::class, ExperimentalGlideComposeApi::class)
@Composable
internal fun WrappedBanner() {
    val year = Year.now().value
    var open by remember { mutableStateOf(false) }
    val lime = Color(0xFFD5FF52)
    Row(Modifier.fillMaxWidth().padding(16.dp, 10.dp).clip(RoundedCornerShape(18.dp))
        .background(Brush.linearGradient(listOf(Color(0xFF5121AD), Color(0xFFB52072))))
        .clickable { open = true }.padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Wrapped $year", color = lime, fontSize = 29.sp, fontWeight = FontWeight.Black)
            Text("Descubre tu año en canciones", color = Color.White)
        }
        Text("↗", color = lime, fontSize = 34.sp)
    }
    if (!open) return
    val context = LocalContext.current
    val player: PlayerViewModel = hiltViewModel()
    val version by listeningHistoryVersion.collectAsState()
    val stats by produceState<ListeningHistoryStats?>(null, year, version) {
        value = withContext(Dispatchers.IO) {
            ListeningHistoryStats(getListeningHistory(context, year = year, limit = Int.MAX_VALUE))
        }
    }
    Dialog({ open = false }, DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(Color(0xFF101010)).safeDrawingPadding()
            .widthIn(max = 540.dp).padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("WRAPPED  /  $year", color = lime, fontWeight = FontWeight.Black, modifier = Modifier.weight(1f))
                TextButton({ open = false }) { Text("Cerrar", color = Color.White) }
            }
            val recap = stats
            if (recap == null) CircularProgressIndicator(color = lime)
            else if (recap.tracks.isEmpty()) Text("Cuando escuches música este año, aparecerá aquí.", color = Color.White)
            else {
                val pager = rememberPagerState(pageCount = { 3 })
                Row(Modifier.padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    repeat(3) { i ->
                        Spacer(Modifier.weight(1f).height(4.dp).background(if (i == pager.currentPage) lime else Color.DarkGray))
                    }
                }
                HorizontalPager(state = pager, modifier = Modifier.weight(1f), pageSpacing = 12.dp) { page ->
                    val base = listOf(Color(0xFF6222CB), Color(0xFFAC1654), Color(0xFF006457))[page]
                    Column(Modifier.fillMaxSize().clip(RoundedCornerShape(24.dp))
                        .background(Brush.verticalGradient(listOf(base, Color(0xFF151126))))
                        .verticalScroll(rememberScrollState()).padding(22.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text(listOf("Tu canción del año", "Tus canciones", "Tus artistas principales")[page],
                            color = Color.White, fontWeight = FontWeight.Black, fontSize = 34.sp, lineHeight = 38.sp)
                        if (page == 0) {
                            val first = recap.tracks.first()
                            GlideImage(model = first.latest.image, contentDescription = null, contentScale = ContentScale.Crop,
                                modifier = Modifier.align(Alignment.CenterHorizontally).widthIn(max = 280.dp).fillMaxWidth()
                                    .aspectRatio(1f).clip(RoundedCornerShape(12.dp)))
                            Text(first.name, fontSize = 28.sp, fontWeight = FontWeight.Black, color = lime)
                            Text("${first.latest.singer} · ${first.plays} veces", color = Color.White)
                            Text("En total escuchaste ${recap.musicPlays} veces tus canciones.\n${recap.musicMinutes} minutos estimados con las duraciones disponibles.", color = Color.White)
                        } else {
                            val rows = if (page == 1) recap.tracks else recap.artists
                            rows.forEachIndexed { index, row ->
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Text("${index + 1}", color = lime, fontSize = 26.sp, fontWeight = FontWeight.Black)
                                    GlideImage(model = row.latest.image, contentDescription = null,
                                        modifier = Modifier.size(52.dp).clip(RoundedCornerShape(6.dp)), contentScale = ContentScale.Crop)
                                    Column(Modifier.weight(1f)) {
                                        Text(row.name, color = Color.White, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                        Text((if (page == 1) row.latest.singer + " · " else "") + "${row.plays} veces", color = lime)
                                    }
                                }
                            }
                        }
                    }
                }
                val queue = remember(recap) { recap.tracks.map { it.latest.asSong() }.filter { it.url.isNotBlank() } }
                if (queue.isNotEmpty()) Button(onClick = {
                    val first = queue.first()
                    player.updateQueue(queue, sourceName = "Wrapped $year")
                    player.updateSongState(first.coverUri, first.title, first.singer, true, first.id, 0, first.album)
                    SongPlayer.playSong(first.url, context, "song/${first.id}")
                    open = false
                }, modifier = Modifier.padding(top = 12.dp), colors = ButtonDefaults.buttonColors(containerColor = lime)) {
                    Text("Reproducir mi top ${queue.size}", color = Color.Black, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}
