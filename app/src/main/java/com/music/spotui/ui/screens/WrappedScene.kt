package com.music.spotui.ui.screens

import androidx.compose.foundation.*
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import com.bumptech.glide.integration.compose.*
import com.music.spotui.R
import com.music.spotui.data.preferences.*
import kotlin.math.*

private val lilac = Color(0xFFAFA4FF)
private val peach = Color(0xFFFF968B)
private val foil = Brush.linearGradient(listOf(Color(0xFFB6AEFF), Color(0xFF9FF4EB), Color(0xFFFFE6A6), Color(0xFFEABEFF)))

// 6x6 frames sampled from the text-free edges of Spotify's 2026 press kit,
// listener_experience/intro.gif and Top_Song_Journey.gif.
@Composable
internal fun LightFrames(song: Boolean, modifier: Modifier, phase: () -> Float) {
    val sheet = ImageBitmap.imageResource(if (song) R.drawable.wrapped_top_song_journey else R.drawable.wrapped_intro)
    Canvas(modifier) {
        val position = phase().coerceIn(0f,1f)*35f
        val frame = position.toInt()
        val dst = IntSize(size.width.toInt(),size.height.toInt())
        fun layer(i: Int, opacity: Float) = drawImage(sheet, IntOffset(i%6*256+2,i/6*192+2),
            IntSize(252,188), dstSize = dst, alpha = opacity, filterQuality = FilterQuality.Low)
        layer(frame, 1f)
        if (position > frame) layer(frame + 1, position - frame)
    }
}

@OptIn(ExperimentalGlideComposeApi::class)
@Composable
internal fun WrappedScene(story: WrappedStory, year: Int, progress: () -> Float, fallback: @Composable (Color) -> Unit) {
    val song = story.title.contains("CANCI") || story.title.contains("DISCOS") || story.title == "EN BUCLE"
    val accent = if (song) peach else lilac
    val artists = story.title == "TUS ARTISTAS" || story.title.startsWith("TU ARTISTA")
    BoxWithConstraints(Modifier.fillMaxSize().clip(RectangleShape).background(Color(0xFF19191A)), contentAlignment = Alignment.Center) {
        if (artists) {
            Box(Modifier.matchParentSize().background(Brush.verticalGradient(listOf(Color(0xFF393378),Color.Black,Color(0xFF2C2456)))))
        } else {
            for (top in listOf(true,false)) LightFrames(song, Modifier.align(if(top) Alignment.TopCenter else Alignment.BottomCenter)
                .fillMaxWidth().fillMaxHeight(if(story.rows.isEmpty()) .32f else .19f).graphicsLayer {
                    rotationZ = if (top) 180f else 0f
                    val wave = sin(progress()*PI.toFloat()*2)
                    scaleX = 1.07f + .06f*wave
                    scaleY = 1.12f - .11f*wave
                    alpha = if (story.rows.isEmpty()) 1f else .6f
                }, progress)
        }
        val panel = Modifier.fillMaxSize().safeDrawingPadding().padding(top=70.dp,bottom=22.dp).padding(horizontal=22.dp)
        when {
            story.title == "TU CALENDARIO MUSICAL" -> {
                val month by remember(story, progress) {
                    derivedStateOf { (progress()*story.rows.size).toInt().coerceIn(story.rows.indices) }
                }
                Column(panel, horizontalAlignment=Alignment.CenterHorizontally, verticalArrangement=Arrangement.Center) {
                    Text(story.headline, color=lilac, fontWeight=FontWeight.Black, fontSize=24.sp)
                    Crossfade(month, animationSpec=tween(300), modifier=Modifier.weight(1f), label="monthlyTop") { i ->
                        val row = story.rows[i]
                        Column(Modifier.fillMaxSize(), horizontalAlignment=Alignment.CenterHorizontally,
                            verticalArrangement=Arrangement.spacedBy(12.dp, Alignment.CenterVertically)) {
                            Text(row.title, fontWeight=FontWeight.Black, fontSize=38.sp, color=Color.White)
                            if (row.image.isNotBlank()) GlideImage(row.image, null, Modifier.weight(1f, false)
                                .widthIn(max=270.dp).aspectRatio(1f).clip(RoundedCornerShape(12.dp)), contentScale=ContentScale.Crop)
                            Text(row.detail, color=Color.White, fontWeight=FontWeight.Bold, fontSize=20.sp,
                                textAlign=TextAlign.Center, maxLines=3, overflow=TextOverflow.Ellipsis)
                            Text(row.note, color=lilac, fontSize=16.sp)
                        }
                    }
                    Row(Modifier.fillMaxWidth().padding(vertical=12.dp), horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                        story.rows.forEachIndexed { i, _ ->
                            Box(Modifier.weight(1f).height(5.dp).background(if (i <= month) lilac else Color.DarkGray,CircleShape))
                        }
                    }
                }
            }
            artists -> {
                val rows = remember(story) { story.rows.ifEmpty { listOf(WrappedRow(story.headline,story.caption,story.image)) } }
                val rank by remember(rows, progress) { derivedStateOf { (rows.lastIndex - (progress()*rows.size*1.22f).toInt()).coerceAtLeast(0) } }
                Column(panel, horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.Center) {
                    Text("Tus artistas  /  #${rank+1}", color=lilac, fontWeight=FontWeight.Black,fontSize=24.sp)
                    Spacer(Modifier.height(20.dp))
                    Box(Modifier.weight(1f,fill=false).widthIn(max=320.dp).fillMaxWidth().aspectRatio(.72f)) {
                        for(i in 0..rank) key(i) {
                            val row = rows[i]
                            Row(Modifier.matchParentSize().graphicsLayer {
                                val level = rank-i
                                val t = (progress()*rows.size*1.22f - (rows.lastIndex-i)).coerceIn(0f,1f)
                                translationX = level*5.dp.toPx() - if(i==rank && i>0) ((t-.74f)/.26f).coerceIn(0f,1f)*size.width*1.6f else 0f
                                rotationZ = level*2f - if(i==rank && i>0) max(0f,t-.74f)*60 else 0f
                                if (rows.size==1) rotationY = -85f*(1f-min(1f,t*5))
                            }.clip(RoundedCornerShape(15.dp)).background(foil).padding(2.dp)) {
                                Column(Modifier.weight(1f).fillMaxHeight().background(if(i==0) Color(0xFF4F41A5) else Color(0xFF111116),RoundedCornerShape(13.dp)).padding(12.dp),
                                    verticalArrangement=Arrangement.SpaceEvenly) {
                                    val photo = row.image
                                    Box(Modifier.weight(1f).aspectRatio(1f).clip(CircleShape).background(foil),contentAlignment=Alignment.Center) {
                                        Text(row.title.take(1),fontSize=50.sp,fontWeight=FontWeight.Black,color=Color.Black)
                                        if(photo.isNotEmpty()) GlideImage(photo,null,Modifier.fillMaxSize(),contentScale=ContentScale.Crop)
                                    }
                                    Text(row.title.uppercase(),fontSize=28.sp,lineHeight=29.sp,maxLines=2,overflow=TextOverflow.Ellipsis,color=Color.White,fontWeight=FontWeight.Black)
                                    Text(row.detail,color=Color.White,fontSize=14.sp,maxLines=4,overflow=TextOverflow.Ellipsis)
                                }
                                Text("$year",Modifier.padding(6.dp),color=Color.Black,fontWeight=FontWeight.Black)
                            }
                        }
                    }
                    Spacer(Modifier.height(18.dp))
                    Text("SPOTIDROID    ✦    WRAPPED",color=lilac,letterSpacing=2.sp,fontSize=12.sp)
                }
            }
            story.title == "TU CANCIÓN N.º 1" -> {
                GlideImage(story.image.ifBlank { story.audio?.coverUri.orEmpty() },null,Modifier.matchParentSize().graphicsLayer {
                    val t = progress()
                    scaleX = .48f + .72f*min(1f,t*3)
                    scaleY = scaleX
                    rotationZ = -12f * max(0f,1f-t*3)
                },contentScale=ContentScale.Crop)
                Box(Modifier.matchParentSize().background(Brush.verticalGradient(listOf(Color.Transparent,Color.Black.copy(.94f)))))
                Column(panel,verticalArrangement=Arrangement.Bottom) {
                    Text("#1",color=peach,fontSize=74.sp,fontWeight=FontWeight.Black)
                    Text(story.headline,color=Color.White,fontWeight=FontWeight.Black,fontSize=38.sp,lineHeight=39.sp)
                    Text(story.caption,color=peach,fontSize=18.sp)
                }
            }
            story.title == "TUS DISCOS" || story.title == "EN BUCLE" -> {
                val disc = story.title == "TUS DISCOS"
                val index by remember(story, progress) { derivedStateOf { ((1-progress())*story.rows.size).toInt().coerceIn(0,story.rows.lastIndex) } }
                val row = story.rows[index]
                Column(panel, horizontalAlignment=Alignment.CenterHorizontally, verticalArrangement=Arrangement.Center) {
                    Text(story.title,color=peach,fontWeight=FontWeight.Bold)
                    Box(Modifier.padding(vertical=18.dp).weight(1f,false).aspectRatio(1f)) {
                        story.rows.forEachIndexed { i,r ->
                            GlideImage(r.image,null,Modifier.matchParentSize().graphicsLayer {
                                val delta = i - ((1-progress())*story.rows.size-.5f).coerceIn(0f,story.rows.lastIndex.toFloat())
                                val distance = abs(delta).coerceAtMost(1f)
                                val eased = distance*distance*(3f-2f*distance)
                                translationX = (if (distance < 1f) sign(delta)*eased else delta) * size.width * 1.14f
                                rotationZ = if(disc) delta*13f else progress()*360f
                            }.clip(if(disc) RoundedCornerShape(6.dp) else CircleShape),contentScale=ContentScale.Crop)
                        }
                    }
                    Text("#${index+1}  "+row.title,color=Color.White,fontSize=24.sp,fontWeight=FontWeight.Black,textAlign=TextAlign.Center)
                    Text(row.detail,color=peach,textAlign=TextAlign.Center)
                }
            }
            else -> fallback(accent)
        }
    }
}
