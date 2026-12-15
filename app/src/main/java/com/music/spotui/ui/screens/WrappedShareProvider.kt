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
internal suspend fun shareWrapped(context: Context, year: Int, summary: WrappedStory) {
    val uri = withContext(Dispatchers.IO) {
        val folder = File(context.cacheDir, "wrapped").apply { mkdirs() }
        val file = File(folder, "Wrapped-$year.png")
        val bitmap = Bitmap.createBitmap(1080, 1920, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(0xFF4823BF.toInt())
            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFFFFACDE.toInt()
                strokeWidth = 6f
                style = Paint.Style.STROKE
            }
            repeat(28) { ring ->
                val path = Path()
                for (i in 0..144) {
                    val angle = i * PI / 72
                    val radius = (100 + 33 * ring) * (1 + .15 * sin(3 * angle) + .09 * cos(5 * angle + ring * .06))
                    val x = (820 + radius * cos(angle)).toFloat()
                    val y = (280 + radius * sin(angle)).toFloat()
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                canvas.drawPath(path, paint)
            }
            paint.style = Paint.Style.FILL
            paint.color = 0xFFFFF5DF.toInt()
            canvas.drawRoundRect(52f, 450f, 1028f, 1830f, 44f, 44f, paint)
            fun line(value: String, y: Float, size: Float, color: Int = 0xFF17131A.toInt()) {
                paint.textSize = size
                paint.color = color
                paint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
                canvas.drawText(TextUtils.ellipsize(value, paint, 850f, TextUtils.TruncateAt.END).toString(), 115f, y, paint)
            }
            line("Wrapped", 638f, 166f)
            line("$year    /    SPOTIDROID", 730f, 48f, 0xFF4823BF.toInt())
            summary.rows.forEachIndexed { index, row ->
                val y = 880f + index * 202f
                line(row.title.uppercase(), y, 35f, 0xFF4823BF.toInt())
                line(row.detail, y + 84f, 72f)
            }
            line(summary.caption, 1740f, 40f)
            file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bitmap.recycle()
        }
        FileProvider.getUriForFile(context, "${context.packageName}.wrapped", file)
    }
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "image/png"
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(intent, "Compartir mi Wrapped"))
}
