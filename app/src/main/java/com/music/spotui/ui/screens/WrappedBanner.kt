package com.music.spotui.ui.screens

import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.bumptech.glide.integration.compose.ExperimentalGlideComposeApi
import com.bumptech.glide.integration.compose.GlideImage
import com.metrolist.spotify.Spotify
import com.music.spotui.data.api.SpotifyTokenProvider
import com.music.spotui.data.preferences.*
import com.music.spotui.di.SongPlayer
import com.music.spotui.ui.viewmodel.PlayerViewModel
import kotlinx.coroutines.*
import java.time.*
import kotlin.math.*

private val ink = Color(0xFF151414)
private val paper = Color(0xFFFFF5DF)
private val palettes = listOf(
    Color(0xFF4823BF) to Color(0xFFFFACDE), Color(0xFF006241) to Color(0xFFE0FF46),
    Color(0xFFFFB8D6) to Color(0xFF5017A3), Color(0xFFFF622C) to ink,
    Color(0xFF1629A6) to paper, Color(0xFFDCF441) to ink
)

// Build the contour paths once per size. Only the transform changes during a story.
private fun Modifier.contours(color: Color, seed: Int) = drawWithCache {
    val paths = List(25) { ring ->
        Path().apply {
            for (step in 0..112) {
                val angle = step * PI * 2 / 112
                val radius = size.minDimension * (.09 + ring * .039) *
                    (1 + .14 * sin(3 * angle + seed) + .09 * cos(5 * angle + ring * .06))
                val x = (size.width * .74 + radius * cos(angle)).toFloat()
                val y = (size.height * .45 + radius * .83 * sin(angle)).toFloat()
                if (step == 0) moveTo(x, y) else lineTo(x, y)
            }
            close()
        }
    }
    val stroke = Stroke(width = 2.dp.toPx())
    onDrawBehind { paths.forEach { drawPath(it, color, style = stroke) } }
}

@Composable
internal fun WrappedBanner() {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val year by produceState(wrappedYear(LocalDate.now()), lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (isActive) {
                val now = ZonedDateTime.now()
                value = wrappedYear(now.toLocalDate())
                val midnight = now.toLocalDate().plusDays(1).atStartOfDay(now.zone)
                delay(Duration.between(now, midnight).toMillis().coerceAtLeast(1L))
            }
        }
    }
    val season = year ?: return
    var open by remember(season) { mutableStateOf(false) }
    val (base, accent) = palettes.first()
    Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)
        .clip(RoundedCornerShape(12.dp)).background(base).clickable { open = true }) {
        Box(Modifier.matchParentSize().contours(accent, 3))
        Box(Modifier.matchParentSize().background(Brush.horizontalGradient(listOf(base, base.copy(.95f), Color.Transparent))))
        Column(Modifier.padding(20.dp)) {
            Text("TU $season EN MÚSICA", color = paper, fontWeight = FontWeight.Bold, letterSpacing = 1.sp, fontSize = 11.sp)
            Text("Wrapped", color = accent, fontSize = 43.sp, lineHeight = 48.sp, letterSpacing = (-2).sp, fontWeight = FontWeight.Black)
            Spacer(Modifier.height(12.dp))
            Text("Ver mi Wrapped", color = ink, fontWeight = FontWeight.Bold, fontSize = 14.sp,
                modifier = Modifier.background(paper, RoundedCornerShape(50)).padding(horizontal = 18.dp, vertical = 10.dp))
        }
    }
    if (!open) return
    val context = LocalContext.current
    val player: PlayerViewModel = hiltViewModel()
    val dismiss = { open = false }
    Dialog(dismiss, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Box(Modifier.fillMaxSize().background(ink), contentAlignment = Alignment.Center) {
            val recap by produceState<AnnualWrapped?>(null, season) {
                value = withContext(Dispatchers.IO) {
                    AnnualWrapped(getListeningHistory(context, year = season, limit = Int.MAX_VALUE), season)
                }
            }
            val profiles by produceState<List<WrappedArtist>>(emptyList(), season) {
                value = withContext(Dispatchers.IO) {
                    withTimeoutOrNull(4000L) {
                        if (!SpotifyTokenProvider.ensureToken(context)) return@withTimeoutOrNull emptyList()
                        Spotify.topArtists("long_term", limit = 50).getOrNull()?.items.orEmpty().map {
                            WrappedArtist(it.name, it.genres, it.images.firstOrNull()?.url.orEmpty())
                        }
                    }.orEmpty()
                }
            }
            val data = recap
            val stories by produceState<List<WrappedStory>?>(null, data, profiles) {
                if (data != null) value = withContext(Dispatchers.Default) { data.stories(profiles) }
            }
            val pages = stories
            if (data == null || pages.isNullOrEmpty()) {
                if (pages == null) CircularProgressIndicator(color = accent)
                else Text("Todavía no hay canciones en tu historial de $season.", color = paper, modifier = Modifier.padding(32.dp))
                IconButton(dismiss, Modifier.align(Alignment.TopEnd).safeDrawingPadding()) {
                    Icon(Icons.Default.Close, "Cerrar", tint = paper)
                }
            } else {
                WrappedReader(pages, season, data.queue.size, dismiss) {
                    val first = data.queue.firstOrNull() ?: return@WrappedReader
                    player.updateQueue(data.queue, sourceName = "Wrapped $season")
                    player.updateSongState(first.coverUri, first.title, first.singer, true, first.id, 0, first.album)
                    SongPlayer.playSong(first.url, context, "song/${first.id}")
                    dismiss()
                }
            }
        }
    }
}

@Composable
private fun WrappedReader(pages: List<WrappedStory>, year: Int, count: Int, close: () -> Unit, play: () -> Unit) {
    val context = LocalContext.current
    var exporting by remember { mutableStateOf(false) }
    val pager = rememberPagerState(pageCount = { pages.size })
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var held by remember { mutableStateOf(false) }
    var paused by remember { mutableStateOf(false) }
    val index = pager.settledPage
    val progress = remember(index) { Animatable(0f) }
    val last = index == pages.lastIndex
    val dragging by pager.interactionSource.collectIsDraggedAsState()
    val stopped = paused || held || dragging
    LaunchedEffect(index, stopped, lifecycle, last) {
        if (stopped || last) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val millis = if (index == 0) 5000 else if (pages[index].rows.isEmpty()) 7800 else 11000
            progress.animateTo(1f, tween((millis * (1f - progress.value)).toInt().coerceAtLeast(1), easing = LinearEasing))
            if (!pager.isScrollInProgress) pager.animateScrollToPage(index + 1)
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val width = minOf(maxWidth, maxHeight * .70f).coerceAtLeast(minOf(360.dp, maxWidth))
        Box(Modifier.width(width).fillMaxHeight()) {
            HorizontalPager(pager, Modifier.fillMaxSize()) { page ->
                val (base, accent) = palettes[page % palettes.size]
                Box(Modifier.fillMaxSize().background(base).pointerInput(page) {
                    detectTapGestures(
                        onPress = {
                            held = true
                            try { tryAwaitRelease() } finally { held = false }
                        },
                        onTap = { point ->
                            val target = page + if (point.x < size.width * .35f) -1 else 1
                            if (target in pages.indices) scope.launch { pager.animateScrollToPage(target) }
                        }
                    )
                }) {
                    Box(Modifier.matchParentSize().graphicsLayer {
                        val t = if (page == index) progress.value else 0f
                        rotationZ = t * 14f
                        scaleX = 1.12f + t * .14f
                        scaleY = scaleX
                    }.contours(accent.copy(.55f), page + 1))
                    Box(Modifier.matchParentSize().background(Brush.verticalGradient(listOf(base.copy(.15f), base, base, base.copy(.3f)))))
                    StoryBody(pages[page], accent, page == pages.lastIndex)
                }
            }
            Column(Modifier.fillMaxWidth().align(Alignment.TopCenter).background(
                Brush.verticalGradient(listOf(ink.copy(.76f), Color.Transparent))).safeDrawingPadding().padding(horizontal = 14.dp)) {
                Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    repeat(pages.size) { i ->
                        Canvas(Modifier.weight(1f).height(3.dp)) {
                            drawRect(Color.White.copy(.34f))
                            val fraction = when { i < index || last -> 1f; i == index -> progress.value; else -> 0f }
                            drawRect(Color.White, size = size.copy(width = size.width * fraction))
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Wrapped $year", color = Color.White, fontWeight = FontWeight.Black, modifier = Modifier.weight(1f))
                    if (!last) IconButton({ paused = !paused }) {
                        Icon(if (paused) Icons.Default.PlayArrow else Icons.Default.Pause, if (paused) "Continuar" else "Pausar", tint = Color.White)
                    }
                    if (last) IconButton(enabled = !exporting, onClick = {
                        exporting = true
                        scope.launch {
                            try {
                                shareWrapped(context, year, pages.last())
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                android.widget.Toast.makeText(context, "No se pudo compartir el resumen", android.widget.Toast.LENGTH_SHORT).show()
                            } finally {
                                exporting = false
                            }
                        }
                    }) { Icon(Icons.Default.Share, "Compartir resumen", tint = Color.White) }
                    IconButton(close) { Icon(Icons.Default.Close, "Cerrar", tint = Color.White) }
                }
            }
            if (last) Row(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button({ paused = false; scope.launch { pager.scrollToPage(0) } },
                    colors = ButtonDefaults.buttonColors(containerColor = ink, contentColor = paper)) { Text("Repetir") }
                if (count > 0) Button(play, colors = ButtonDefaults.buttonColors(containerColor = paper, contentColor = ink)) {
                    Text("Escuchar mi top $count", fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@OptIn(ExperimentalGlideComposeApi::class)
@Composable
private fun StoryBody(story: WrappedStory, accent: Color, last: Boolean) {
    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(top = 66.dp, bottom = if (last) 78.dp else 14.dp)
        .verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically)) {
        Text(story.title, color = accent, fontSize = 13.sp, letterSpacing = 1.5.sp, fontWeight = FontWeight.Bold)
        if (story.image.isNotBlank()) {
            GlideImage(story.image, null, Modifier.align(Alignment.CenterHorizontally).widthIn(max = 280.dp)
                .fillMaxWidth(.86f).aspectRatio(1f).graphicsLayer { rotationZ = -4f }
                .background(paper).padding(7.dp), contentScale = ContentScale.Crop)
        }
        val font = when {
            story.headline.length > 23 -> 32
            story.rows.isNotEmpty() || story.headline.length > 14 -> 39
            else -> 58
        }
        Text(story.headline, color = accent, fontSize = font.sp, lineHeight = font.sp,
            letterSpacing = (-1.6).sp, fontWeight = FontWeight.Black)
        Text(story.caption, color = accent, fontSize = 17.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold)
        story.rows.forEachIndexed { i, row ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (!last) Text("${i + 1}", color = accent, fontSize = 25.sp, fontWeight = FontWeight.Black, modifier = Modifier.width(22.dp))
                if (row.image.isNotBlank()) GlideImage(row.image, null, Modifier.size(46.dp).clip(RoundedCornerShape(5.dp)), contentScale = ContentScale.Crop)
                Column(Modifier.weight(1f)) {
                    Text(row.title, color = accent, fontWeight = FontWeight.Black, fontSize = 17.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(row.detail, color = accent, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}
