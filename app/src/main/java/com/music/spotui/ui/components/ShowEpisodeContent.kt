package com.music.spotui.ui.components

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.foundation.border
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.music.spotui.data.entity.SongsModel
import com.music.spotui.data.preferences.PodcastResumeStore
import com.music.spotui.ui.notification.PodcastCover
import com.music.spotui.ui.screens.buildEpisodePreview

internal fun episodeDisplayOrder(size: Int, limit: Int, featured: Int): List<Int> = buildList {
    if (featured in 0 until size) add(featured)
    for (index in 0 until minOf(size, limit)) if (index != featured) add(index)
}

@Composable
internal fun ShowEpisodeContent(
    episode: SongsModel, showName: String, cover: String, featured: Boolean,
    active: Boolean, playing: Boolean, date: String, duration: String,
    onAdd: () -> Unit, onOptions: () -> Unit, onPlay: () -> Unit,
) {
    val context = LocalContext.current
    val green = Color(0xFF1ED760)
    val muted = Color(0xFFB3B3B3)
    val progress by remember(episode.url) { PodcastResumeStore.observeEpisode(episode.url) }.collectAsState()
    val art = PodcastCover.preferredUri(context, episode).ifBlank { cover }
    val panel = if (featured) Modifier.background(Brush.verticalGradient(listOf(
        lerp(Color(0xFF212121), rememberCollectionAccent(cover), .45f), Color(0xFF212121)
    )), RoundedCornerShape(16.dp)).padding(14.dp) else Modifier
    Column(Modifier.fillMaxWidth().then(panel), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (featured) {
            EpisodeArtwork(episode, Modifier.fillMaxWidth().aspectRatio(2.55f), imageOverride = art, showProgress = false)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (!featured) {
                EpisodeArtwork(episode, Modifier.width(116.dp).height(70.dp), imageOverride = art, showProgress = false)
                Spacer(Modifier.width(12.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(episode.title, color = if (active) green else Color.White, fontWeight = FontWeight.Bold,
                    fontSize = if (featured) 20.sp else 16.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (!featured) Text(showName, color = muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        val preview = remember(episode.description) { buildEpisodePreview(episode.description) }
        if (preview.isNotBlank() && preview != episode.title) {
            var expanded by remember(episode.url) { mutableStateOf(false) }
            val full = remember(episode.description) {
                android.text.Html.fromHtml(episode.description.replace("\n", "<br>"),
                    android.text.Html.FROM_HTML_MODE_COMPACT).toString().trim()
            }
            Text(if (expanded) full else preview, color = muted, fontSize = 14.sp, lineHeight = 20.sp,
                maxLines = if (expanded) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth().clickable(onClickLabel = if (expanded) "Ocultar descripción"
                    else "Leer descripción") { expanded = !expanded })
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(listOf(date, when {
                (progress?.fraction ?: 0f) >= 1f -> "Reproducido"
                (progress?.fraction ?: 0f) > 0f -> "Quedan " + (((progress?.durationMs ?: 0L) -
                    (progress?.positionMs ?: 0L) + 59999L) / 60000L) + " min"
                else -> duration
            }).filter { it.isNotBlank() }.joinToString(" · "), color = muted, fontSize = 13.sp,
                modifier = Modifier.widthIn(max = 200.dp).padding(end = 8.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
            progress?.takeIf { it.fraction > 0f }?.let {
                LinearProgressIndicator(progress = { it.fraction }, modifier = Modifier.width(62.dp), color = green)
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onAdd) { Icon(Icons.Default.Add, "Añadir a la cola", tint = muted,
                modifier = Modifier.size(21.dp).border(1.5.dp, muted, CircleShape).padding(2.dp)) }
            EpisodeDownloadButton(episode)
            val id = episode.url.removePrefix("yt_ep:").substringBefore('|')
            if (episode.url.startsWith("yt_ep:") && id.matches(Regex("[A-Za-z0-9_-]{11}"))) {
                IconButton(onClick = {
                    context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, "https://youtu.be/" + id)
                    }, null))
                }) { Icon(Icons.Default.Share, "Compartir", tint = muted, modifier = Modifier.size(20.dp)) }
            }
            Spacer(Modifier.weight(1f))
            IconButton(onClick = onOptions) { Icon(Icons.Default.MoreHoriz, "Más opciones", tint = muted) }
            IconButton(onClick = onPlay) {
                Box(Modifier.size(36.dp).background(Color.White, CircleShape), contentAlignment = Alignment.Center) {
                    Icon(if (playing) Icons.Default.Pause else Icons.Default.PlayArrow,
                        if (playing) "Pausar" else "Reproducir", tint = Color.Black)
                }
            }
        }
    }
}
