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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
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
import kotlinx.coroutines.flow.first
import java.time.*
import kotlin.math.*

private val ink = Color(0xFF151414)
private val paper = Color(0xFFFFF5DF)
@Composable
internal fun rememberWrappedSeason(): Int? {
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
    return year
}

@Composable
internal fun WrappedHub(season: Int, nav: androidx.navigation.NavController) {
    val context = LocalContext.current
    val player: PlayerViewModel = hiltViewModel()
    var chapter by remember(season) { mutableStateOf<String?>(null) }
    val dismiss = { chapter = null }
    val recap by produceState<AnnualWrapped?>(null, season) {
        value = withContext(Dispatchers.IO) {
            AnnualWrapped(getListeningHistory(context, year = season, limit = Int.MAX_VALUE), season,
                trackedMs = com.music.spotui.sync.DailyListening.read(context, season).sumOf { it.music })
        }
    }
    val data = recap
    val profiles by produceState<List<WrappedArtist>>(emptyList(), data) {
        if (data == null || data.queue.isEmpty()) return@produceState
        withContext(Dispatchers.IO) {
            if (!SpotifyTokenProvider.ensureToken(context)) return@withContext
            val artists = withTimeoutOrNull(4000L) {
                Spotify.topArtists("long_term", limit = 50).getOrNull()?.items.orEmpty()
                    .map { WrappedArtist(it.name, it.genres, it.images.firstOrNull()?.url.orEmpty()) }
            }.orEmpty().toMutableList()
            value = artists.toList()
            // The year's top artists can differ from the first 100 tracks and lifetime favourites.
            data.portraitTargets.chunked(3).forEach { batch ->
                val resolved = batch.map { (name, trackId) ->
                    val old = artists.firstOrNull { it.name.equals(name, true) }
                    async {
                        if (old != null && old.image.isNotBlank() && old.genres.isNotEmpty()) return@async old
                        val id = if (trackId.isEmpty()) null else withTimeoutOrNull(3000L) {
                            com.music.spotui.data.api.LyricsApi.registeredSong(trackId)?.artistIds
                                ?.substringBefore(",")?.trim()?.takeIf { it.length == 22 }
                                ?: Spotify.track(trackId).getOrNull()?.artists?.firstOrNull { it.name.equals(name,true) }?.id
                        }
                        val artist = id?.let { withTimeoutOrNull(3500L) { Spotify.catalogArtist(it).getOrNull() } }
                            ?.takeIf { it.name.equals(name, true) }
                        val photo = old?.image.orEmpty().ifBlank { artist?.images?.firstOrNull()?.url.orEmpty() }
                            .ifBlank {
                                id?.let { withTimeoutOrNull(3500L) {
                                    val profile = Spotify.artistOverview(it).getOrNull()
                                    (profile?.avatarImages.orEmpty() + profile?.headerImages.orEmpty()).firstOrNull()?.url
                                } }.orEmpty()
                            }
                        val hit = if (photo.isBlank()) withTimeoutOrNull(3500L) {
                            Spotify.search(name, types = listOf("artist"), limit = 5).getOrNull()?.artists?.items
                                ?.firstOrNull { it.name.equals(name, true) && (id == null || id == it.id) }
                        } else null
                        WrappedArtist(name, old?.genres.orEmpty().ifEmpty { artist?.genres.orEmpty() }.ifEmpty { hit?.genres.orEmpty() },
                            photo.ifBlank { hit?.images?.firstOrNull()?.url.orEmpty() })
                    }
                }.awaitAll()
                artists.removeAll { existing -> resolved.any { it.name.equals(existing.name, true) } }
                artists.addAll(resolved)
                value = artists.toList()
            }
        }
    }
    val stories by produceState<List<WrappedStory>?>(null, data, profiles) {
        if (data != null) value = withContext(Dispatchers.Default) { data.stories(profiles) }
    }

    val pages = stories
    val mixes by produceState<List<WrappedMix>>(emptyList(), data, profiles) {
        if (data != null) value = withContext(Dispatchers.Default) { data.mixes(profiles) }
    }
    val mixScope = rememberCoroutineScope()
    var opening by remember { mutableStateOf(false) }
    WrappedLanding(season, mixes) { key ->
        if (key.isEmpty()) chapter = ""
        else if (!opening) mixes.firstOrNull { it.name == key }?.let { mix ->
            opening = true
            mixScope.launch {
                try {
                    val id = cacheWrappedMix(context, mix, season)
                    nav.navigate(com.music.spotui.ui.navigation.playlistRoute(id, mix.name))
                } catch (_: java.io.IOException) {
                    android.widget.Toast.makeText(context, "No se pudo abrir la lista", android.widget.Toast.LENGTH_SHORT).show()
                } finally { opening = false }
            }
        }
    }
    if (chapter == null) return
    Dialog(dismiss, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Box(Modifier.fillMaxSize().background(ink), contentAlignment = Alignment.Center) {
            val accent = Color(0xFFABA4FF)

            if (data == null || pages.isNullOrEmpty()) {
                if (pages == null) CircularProgressIndicator(color = accent)
                else Text("Todavía no hay canciones en tu historial de $season.", color = paper, modifier = Modifier.padding(32.dp))
                IconButton(dismiss, Modifier.align(Alignment.TopEnd).safeDrawingPadding()) {
                    Icon(Icons.Default.Close, "Cerrar", tint = paper)
                }
            } else {
                WrappedReader(pages, season, data.queue, dismiss) {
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
private fun WrappedReader(pages: List<WrappedStory>, year: Int, queue: List<com.music.spotui.data.entity.SongsModel>, close: () -> Unit, play: () -> Unit) {
    val context = LocalContext.current
    var exporting by remember { mutableStateOf(false) }
    val count = queue.size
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
    var muted by remember { mutableStateOf(false) }
    val current = pages[index].audio?.takeIf { it.url.isNotBlank() }
    val next = pages.drop(index + 1).firstNotNullOfOrNull { it.audio?.takeIf { s -> s.url.isNotBlank() && s.url != current?.url } }
    val playing = WrappedAudio(current, next, muted, stopped)
    var started by remember { mutableStateOf(false) }
    val audible by rememberUpdatedState(playing)
    val silent by rememberUpdatedState(muted)
    LaunchedEffect(Unit) {
        if (current != null) withTimeoutOrNull(11000L) { snapshotFlow { audible || silent }.first { it } }
        started = true
    }
    if (!started) {
        Box(Modifier.fillMaxSize().background(ink), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                PlayingBars()
                Text("Preparando tu Wrapped", color = paper, modifier = Modifier.padding(16.dp))
                TextButton({ muted = true }) { Text("Continuar sin sonido", color = paper) }
            }
            IconButton(close, Modifier.align(Alignment.TopEnd).safeDrawingPadding()) {
                Icon(Icons.Default.Close, "Cerrar", tint = paper)
            }
        }
        return
    }
    val recap by produceState<android.graphics.Bitmap?>(null, pages.last(), index >= pages.lastIndex - 1) {
        if (index >= pages.lastIndex - 1) value = recapBitmap(context, year, pages.last())
    }
    val entrance = remember(index) { Animatable(0f) }
    LaunchedEffect(index) { entrance.animateTo(1f, tween(1900, easing = FastOutSlowInEasing)) }
    LaunchedEffect(index, stopped, lifecycle, last) {
        if (stopped || last) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (index != 0 && progress.value == 0f && current != null) withTimeoutOrNull(4000L) {
                snapshotFlow { audible || silent }.first { it }
            }
            val millis = when {
                index == 0 -> 7000
                pages[index].title == "TU CALENDARIO MUSICAL" -> maxOf(8000, pages[index].rows.size * 1800)
                pages[index].rows.isEmpty() -> 9500
                else -> 12500
            }
            progress.animateTo(1f, tween((millis * (1f - progress.value)).toInt().coerceAtLeast(1), easing = LinearEasing))
            if (!pager.isScrollInProgress) pager.animateScrollToPage(index + 1)
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val framed = maxWidth > maxHeight * .68f
        val width = if (framed) maxHeight * 9f / 16f else maxWidth
        val shape = RoundedCornerShape(if (framed) 20.dp else 0.dp)
        Box(Modifier.fillMaxSize()) {
            HorizontalPager(pager, Modifier.fillMaxSize()) { page ->
                val base = Color(0xFF151517)
                Box(Modifier.fillMaxSize().background(base).pointerInput(page) {
                    detectTapGestures(
                        onPress = {
                            held = true
                            try { tryAwaitRelease() } finally { held = false }
                        },
                        onLongPress = {},
                        onTap = { point ->
                            val target = page + if (point.x < size.width * .5f) -1 else 1
                            if (target in pages.indices) scope.launch { pager.animateScrollToPage(target) }
                        }
                    )
                }) {
                    Box(Modifier.align(Alignment.Center).width(width).fillMaxHeight().clip(shape)) {
                        if (page == pages.lastIndex) {
                            val card = recap
                            if (card == null) CircularProgressIndicator(Modifier.align(Alignment.Center))
                            else Image(card.asImageBitmap(), "Tu resumen de Wrapped", Modifier.fillMaxSize()
                                .safeDrawingPadding().padding(top = 70.dp, bottom = 82.dp).graphicsLayer {
                                    val t = if (last) entrance.value else 0f
                                    rotationZ = 11f * (1f - t)
                                    scaleX = .65f + .35f*t + .12f*sin(t*PI.toFloat())
                                    scaleY = scaleX
                                })
                        } else WrappedScene(pages[page], year, { if (page == index) progress.value else 0f }) { tint ->
                            StoryBody(pages[page], tint, false, if (page == index) entrance else null)
                        }
                    }
                }
            }
            Column(Modifier.width(width).align(Alignment.TopCenter).clip(RoundedCornerShape(topStart = if (framed) 20.dp else 0.dp, topEnd = if (framed) 20.dp else 0.dp)).background(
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
                    Column(Modifier.weight(1f)) {
                        Text("Wrapped $year", color = Color.White, fontWeight = FontWeight.Black)
                        if (current != null && playing) Text("♪ ${current.title} · ${current.singer}", color = Color.White,
                            fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (playing && !muted) PlayingBars()
                    if (current != null) IconButton({ muted = !muted }) {
                        Icon(if (muted) Icons.Default.VolumeOff else Icons.Default.VolumeUp,
                            if (muted) "Activar sonido" else "Silenciar", tint = Color.White)
                    }
                    if (!last) IconButton({ paused = !paused }) {
                        Icon(if (paused) Icons.Default.PlayArrow else Icons.Default.Pause, if (paused) "Continuar" else "Pausar", tint = Color.White)
                    }
                    IconButton(close) { Icon(Icons.Default.Close, "Cerrar", tint = Color.White) }
                }
            }
            if (last) Row(Modifier.align(Alignment.BottomCenter).width(width).navigationBarsPadding().padding(bottom = 16.dp),
                horizontalArrangement = Arrangement.SpaceEvenly) {
                Button({ paused = false; scope.launch { pager.scrollToPage(0) } },
                    colors = ButtonDefaults.buttonColors(containerColor = ink, contentColor = paper)) { Text("Repetir") }
                Button(enabled = recap != null && !exporting, onClick = {
                    val card = recap ?: return@Button
                    exporting = true
                    scope.launch {
                        try { shareWrapped(context, year, card) }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) {
                            android.widget.Toast.makeText(context, "No se pudo compartir el resumen", android.widget.Toast.LENGTH_SHORT).show()
                        } finally { exporting = false }
                    }
                }, colors = ButtonDefaults.buttonColors(containerColor = paper, contentColor = ink)) {
                    Icon(Icons.Default.Share, null, Modifier.size(18.dp))
                    Text(" Compartir", fontWeight = FontWeight.Bold)
                }
                if (count > 0) IconButton(play) { Icon(Icons.Default.PlayArrow, "Escuchar mi top $count", tint = Color.White) }
            }
        }
    }
}

@Composable
private fun PlayingBars() {
    val wave by rememberInfiniteTransition(label = "soundtrack").animateFloat(0f, 2f * PI.toFloat(),
        infiniteRepeatable(tween(840, easing = LinearEasing)), label = "meters")
    Canvas(Modifier.size(24.dp)) {
        repeat(5) { bar ->
            val h = size.height * (.55f + .38f * sin(wave + bar * 2.4f))
            val x = size.width * (bar + .5f) / 5
            drawLine(Color.White, Offset(x, (size.height-h)/2), Offset(x, (size.height+h)/2),
                strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
        }
    }
}

@OptIn(ExperimentalGlideComposeApi::class)
@Composable
private fun StoryBody(story: WrappedStory, accent: Color, last: Boolean, entrance: Animatable<Float, AnimationVector1D>?) {
    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(top = 66.dp, bottom = if (last) 78.dp else 14.dp)
        .verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically)) {
        Text(story.title, color = accent, fontSize = 13.sp, letterSpacing = 1.5.sp, fontWeight = FontWeight.Bold)
        val font = when {
            story.title == "TIEMPO DE ESCUCHA" -> 74
            story.headline.length > 23 -> 32
            story.rows.isNotEmpty() || story.headline.length > 14 -> 39
            else -> 58
        }
        if (story.headline.startsWith("Wrapped\n")) {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                story.headline.lines().forEachIndexed { line, word ->
                    Row {
                        word.forEachIndexed { i, letter ->
                            Text(letter.toString(), color = if (line == 0) accent else paper,
                                fontSize = if (line == 0) 48.sp else 78.sp, fontWeight = FontWeight.Black,
                                modifier = Modifier.graphicsLayer {
                                    val t = ((entrance?.value ?: 1f) * 2.4f - i * .12f - line * .65f).coerceIn(0f, 1f)
                                    translationY = (1f - t) * size.height * (if (line == 0) -2f else 2f)
                                    rotationZ = (1f - t) * (if (i % 2 == 0) 45f else -45f)
                                    scaleX = t + .28f * sin(t * PI.toFloat())
                                    scaleY = scaleX
                                    alpha = t
                                })
                        }
                    }
                }
            }
        } else {
        WrappedHeadline(story.headline, entrance, accent, font)
        }
        Text(story.caption, color = accent, fontSize = 17.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold)
        if (story.trend.isNotEmpty()) {
            Canvas(Modifier.fillMaxWidth().height(106.dp)) {
                if (story.title.contains("MES A MES")) {
                    val peak = story.trend.max().coerceAtLeast(1)
                    val points = story.trend.mapIndexed { i, n ->
                        Offset(size.width * (i+.5f)/12f, size.height*(.9f-.8f*n/peak))
                    }
                    val cursor = (entrance?.value ?: 0f) * points.lastIndex
                    points.zipWithNext().forEachIndexed { i, (a,b) ->
                        if (cursor >= i) {
                            val end = a + (b-a) * (cursor-i).coerceIn(0f,1f)
                            drawLine(accent, a, end, 3.dp.toPx(), StrokeCap.Round)
                            drawCircle(accent, 4.dp.toPx(), a)
                            if (cursor <= i+1) drawCircle(accent, 8.dp.toPx(), end)
                        }
                    }
                    return@Canvas
                }
                val slot = size.width / story.trend.size
                val peak = story.trend.max().coerceAtLeast(1)
                story.trend.forEachIndexed { i, n ->
                    val t = ((entrance?.value ?: 0f)*2f - i/12f).coerceIn(0f,1f)
                    val h = max(3f, size.height * t * n / peak)
                    drawRoundRect(accent.copy(if (n == peak) 1f else .55f), Offset(i*slot, size.height-h),
                        androidx.compose.ui.geometry.Size(slot*.74f,h), androidx.compose.ui.geometry.CornerRadius(6f))
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                "EFMAMJJASOND".forEach { Text(it.toString(), color = accent, fontSize = 11.sp) }
            }
        }
        story.rows.forEachIndexed { i, row ->
            Row(Modifier.fillMaxWidth().graphicsLayer {
                val t = ((entrance?.value ?: 0f) * 2f - (story.rows.lastIndex-i) * .22f).coerceIn(0f,1f)
                translationX = (if (i % 2 == 0) -1 else 1) * (1f - t) * size.width
                rotationZ = (1f - t) * (if (i % 2 == 0) -12f else 12f)
                scaleX = 1f + .12f * sin(t * PI.toFloat())
                scaleY = scaleX
                alpha = t
            }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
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

@Composable
private fun WrappedHeadline(label: String, entrance: Animatable<Float, AnimationVector1D>?, accent: Color, font: Int) {
    val digits = remember(label) { label.replace(".", "").toLongOrNull() }
    val formatter = remember { java.text.NumberFormat.getIntegerInstance(java.util.Locale.forLanguageTag("es-ES")) }
    val headline = if (digits == null || entrance == null) label else formatter.format((digits * entrance.value.toDouble()).toLong())
    Text(headline, modifier = Modifier.graphicsLayer {
        val t = entrance?.value ?: 0f
        translationX = (t - 1f) * size.width
        alpha = (t * 3f).coerceAtMost(1f)
    }, color = accent, fontSize = font.sp, lineHeight = font.sp,
        letterSpacing = (-1.6).sp, fontWeight = FontWeight.Black)
}
