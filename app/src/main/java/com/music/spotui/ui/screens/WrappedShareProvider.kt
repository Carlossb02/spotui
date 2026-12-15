package com.music.spotui.ui.screens

import android.content.Context
import android.content.Intent
import android.graphics.*
import android.text.TextPaint
import android.text.TextUtils
import androidx.core.content.FileProvider
import com.music.spotui.data.preferences.WrappedStory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.*

class WrappedShareProvider : FileProvider()

/** Fixed portrait export, independent of tablet orientation, controls and scrolling. */
internal suspend fun recapBitmap(context: Context, year: Int, summary: WrappedStory) = withContext(Dispatchers.IO) {
    val bitmap = Bitmap.createBitmap(1080, 1920, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    canvas.drawColor(0xFF101016.toInt())
    val paint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    val lavender = 0xFFB7AAFF.toInt()
    val lime = 0xFFDAFF80.toInt()
    paint.shader = LinearGradient(0f,0f,1080f,880f, intArrayOf(lavender, lime, 0xFFFFB895.toInt(),lavender), null, Shader.TileMode.MIRROR)
    paint.style = Paint.Style.STROKE
    paint.strokeWidth = 9f
    repeat(45) { i ->
        canvas.save()
        canvas.rotate(i * 3f, 540f, 460f)
        val r = 270f + i * 12f
        canvas.drawOval(540f-r, 460f-r*.73f, 540f+r, 460f+r*.73f, paint)
        canvas.restore()
    }
    paint.shader = null
    paint.style = Paint.Style.FILL
    paint.color = 0xFF101016.toInt()
    canvas.drawRect(0f, 810f, 1080f, 1920f, paint)
    fun line(value: String, x: Float, y: Float, size: Float, color: Int = Color.WHITE, width: Float = 950f) {
        paint.textSize = size
        paint.color = color
        paint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
        canvas.drawText(TextUtils.ellipsize(value, paint, width, TextUtils.TruncateAt.END).toString(), x, y, paint)
    }
    paint.color = 0xFF211B39.toInt()
    canvas.drawRoundRect(223f,90f,857f,724f,38f,38f,paint)
    line(year.toString(), 277f, 475f, 218f, lime)
    if (summary.image.isNotBlank()) {
        val target = com.bumptech.glide.Glide.with(context.applicationContext).asBitmap().load(summary.image)
            .centerCrop().disallowHardwareConfig().submit(634,634)
        try {
            val cover = target.get(3, java.util.concurrent.TimeUnit.SECONDS)
            canvas.save()
            canvas.clipPath(Path().apply { addRoundRect(223f,90f,857f,724f,38f,38f,Path.Direction.CW) })
            canvas.drawBitmap(cover,223f,90f,paint)
            canvas.restore()
        } catch (_: java.util.concurrent.ExecutionException) { }
        catch (_: java.util.concurrent.TimeoutException) { }
        finally { com.bumptech.glide.Glide.with(context.applicationContext).clear(target) }
    }
    line("Wrapped $year", 54f, 942f, 116f, lavender)
    listOf("Artistas" to summary.topArtists, "Canciones" to summary.topSongs).forEachIndexed { column, (label, names) ->
        val x = 56f + column * 496f
        line(label, x, 1055f, 53f, lime)
        names.forEachIndexed { i, name ->
            line((i+1).toString(), x, 1135f+i*72f, 40f, lavender)
            line(name, x+53f, 1135f+i*72f, 41f, width = 412f)
        }
    }
    val facts = summary.rows.filter { it.title != "Canción" && it.title != "Artista" }.take(2)
    facts.forEachIndexed { i, row ->
        val x = 56f + 496f*i
        line(row.title, x, 1560f, 39f, lime)
        line(row.detail, x, 1652f, 72f, width = 465f)
    }
    line(summary.caption, 56f, 1752f, 40f)
    line("●  Spotidroid", 56f, 1862f, 48f, lavender)
    bitmap
}

internal suspend fun shareWrapped(context: Context, year: Int, bitmap: Bitmap) {
    val uri = withContext(Dispatchers.IO) {
        val folder = File(context.cacheDir, "wrapped").apply { mkdirs() }
        val file = File(folder, "Wrapped-$year.png")
        file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        FileProvider.getUriForFile(context, context.packageName + ".wrapped", file)
    }
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "image/png"
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(intent, "Compartir mi Wrapped"))
}
