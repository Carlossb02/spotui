package com.music.spotui.ui.screens

import android.graphics.Bitmap
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.music.spotui.data.preferences.WrappedStory
import kotlinx.coroutines.*
import kotlin.math.*

private val iridescent = listOf(Color(0xFFA8ECFF), Color(0xFFBDDF73), Color(0xFFFFDA83), Color(0xFF9170FD), Color(0xFF99CFFF))
private data class Shortcut(val name: String, val symbol: String, val chapter: String)

@Composable
internal fun WrappedLanding(year: Int, pages: List<WrappedStory>?, count: Int, open: (String) -> Unit, play: () -> Unit) {
    val shortcuts = remember(year, pages, count) {
        val sections = pages.orEmpty().map { it.title }.toSet()
        buildList {
            add(Shortcut("Tu Wrapped", "$year", ""))
            if (count > 0) add(Shortcut("Tus canciones más escuchadas en $year", "▶", "play"))
            fun chapter(name: String, icon: String, key: String) {
                if (key in sections) add(Shortcut(name, icon, key))
            }
            chapter("Tu artista favorito", "★", "TU ARTISTA N.º 1")
            chapter("Tus géneros", "♫", "TUS GÉNEROS")
            chapter("El $year en música", "♪", "TUS CANCIONES")
            chapter("Tu año en minutos", "◷", "TIEMPO DE ESCUCHA")
            chapter("Tus artistas de $year", "✦", "TUS ARTISTAS")
            chapter("Tu mes más musical", "◎", "TU MES MÁS MUSICAL")
            chapter("Tu resumen", "↗", "WRAPPED $year")
        }.take(8)
    }
    val state = rememberLazyListState()
    val visible by remember { derivedStateOf { state.layoutInfo.visibleItemsInfo.any { it.key == "hero" } } }
    val art by produceState<ImageBitmap?>(null) { value = withContext(Dispatchers.Default) { wrappedLight() } }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val columns = if (maxWidth >= 780.dp) 4 else if (maxWidth >= 560.dp) 3 else 2
        val height = (maxWidth * .27f).coerceIn(235.dp, 375.dp)
        LazyColumn(state = state, contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 175.dp)) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    shortcuts.chunked(columns).forEach { group ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            group.forEach { link ->
                                Row(Modifier.weight(1f).height(58.dp).clip(RoundedCornerShape(5.dp))
                                    .background(Color(0xFF292929)).clickable {
                                        if (link.chapter == "play") play() else open(link.chapter)
                                    }, verticalAlignment = Alignment.CenterVertically) {
                                    CoverTile(art, link.symbol, shortcuts.indexOf(link), Modifier.size(52.dp))
                                    Text(link.name, color = Color.White, fontWeight = FontWeight.Bold,
                                        fontSize = 13.sp, lineHeight = 16.sp, maxLines = 3, overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(horizontal = 8.dp))
                                }
                            }
                            repeat(columns - group.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                }
            }
            item(key = "hero") {
                Spacer(Modifier.height(24.dp))
                WrappedHero(year, art, visible, Modifier.fillMaxWidth().height(height)) { open("") }
            }
            if (count > 0) item {
                Text("Especialmente para ti", fontSize = 24.sp, fontWeight = FontWeight.Black, color = Color.White,
                    modifier = Modifier.padding(top = 30.dp, bottom = 12.dp))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    val cards = shortcuts.filter { it.chapter in setOf("play", "TUS ARTISTAS", "TUS GÉNEROS", "TIEMPO DE ESCUCHA") }
                    items(cards.size) { index ->
                        val card = cards[index]
                        CoverTile(art, card.name, index + 1, Modifier.size(158.dp).clip(RoundedCornerShape(7.dp))
                            .clickable { if (card.chapter == "play") play() else open(card.chapter) }, large = true)
                    }
                }
            }
        }
    }
}

@Composable
private fun CoverTile(art: ImageBitmap?, label: String, index: Int, modifier: Modifier, large: Boolean = false) {
    Box(modifier.clip(RoundedCornerShape(4.dp)).background(Color(0xFF17171A)), contentAlignment = Alignment.Center) {
        if (art != null) Image(art, null, Modifier.matchParentSize().graphicsLayer {
            rotationZ = (index % 4) * 90f
            scaleX = 1.15f
            scaleY = 1.15f
        }, contentScale = ContentScale.FillBounds)
        Text(label, color = iridescent[index % iridescent.size], fontWeight = FontWeight.Black,
            textAlign = TextAlign.Center, fontSize = if (large) 19.sp else if (label.length > 1) 15.sp else 25.sp,
            lineHeight = 21.sp, modifier = Modifier.padding(if (large) 10.dp else 2.dp))
    }
}

// Bake the soft edges once, then let the compositor animate the light layers.
private fun wrappedLight(): ImageBitmap {
    val n = 320
    val pixels = IntArray(n * n)
    for (i in pixels.indices) {
        val x = (i % n - 160) / 160f
        val y = (i / n - 160) / 160f
        val radius = sqrt(x*x + y*y)
        val mask = (abs(y) / max(radius, .01f)).pow(5)
        fun band(center: Float, width: Float) = exp(-((radius - center) / width).pow(2)) * mask
        val blue = band(.58f, .105f)
        val violet = band(.86f, .14f)
        val lime = band(.94f, .057f)
        fun channel(value: Float) = value.toInt().coerceIn(0, 255)
        pixels[i] = android.graphics.Color.rgb(channel(18 + blue*116 + violet*93 + lime*82),
            channel(18 + blue*128 + violet*75 + lime*145), channel(22 + blue*230 + violet*235 + lime*20))
    }
    return Bitmap.createBitmap(pixels, n, n, Bitmap.Config.ARGB_8888).asImageBitmap()
}

@Composable
private fun WrappedHero(year: Int, art: ImageBitmap?, visible: Boolean, modifier: Modifier, open: () -> Unit) {
    val phase = remember { Animatable(0f) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(visible, lifecycle) {
        if (visible) lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (isActive) {
                phase.animateTo(1f, tween(((1f - phase.value) * 9000).toInt().coerceAtLeast(1), easing = LinearEasing))
                phase.snapTo(0f)
            }
        }
    }
    val shape = RoundedCornerShape(18.dp)
    Box(modifier.clip(shape).background(Color(0xFF131316))
        .border(3.dp, Brush.linearGradient(iridescent), shape).clickable(onClick = open),
        contentAlignment = Alignment.Center) {
        if (art != null) repeat(2) { layer ->
            Image(art, null, Modifier.matchParentSize().graphicsLayer {
                val angle = phase.value * 2f * PI.toFloat()
                scaleX = (if (layer == 0) 1.1f else 1.65f) + .13f * sin(angle)
                scaleY = (if (layer == 0) 1.08f else 1.46f) + .15f * cos(angle)
                translationX = size.width * .045f * sin(angle + layer * PI.toFloat())
                rotationZ = 3f * sin(angle)
                alpha = if (layer == 0) 1f else .24f + .12f * cos(angle)
            }, contentScale = ContentScale.FillBounds)
        }
        Box(Modifier.matchParentSize().drawWithCache {
            val random = kotlin.random.Random(42)
            val dots = List(4800) { Offset(random.nextFloat()*size.width, random.nextFloat()*size.height) }
            onDrawBehind { drawPoints(dots, PointMode.Points, Color.White.copy(.045f), 1.2.dp.toPx()) }
        })
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text("Tu Wrapped $year", color = Color(0xFFB7B4FF), fontSize = 28.sp, fontWeight = FontWeight.Bold)
            Text("Descubre la banda sonora de tu año.", color = Color(0xFFCAC6F4), fontSize = 15.sp,
                modifier = Modifier.padding(top = 8.dp))
        }
        Text("¡Vamos allá!", color = Color.Black, fontWeight = FontWeight.Bold,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 22.dp)
                .background(Color.White, RoundedCornerShape(50)).padding(horizontal = 19.dp, vertical = 10.dp))
    }
}
