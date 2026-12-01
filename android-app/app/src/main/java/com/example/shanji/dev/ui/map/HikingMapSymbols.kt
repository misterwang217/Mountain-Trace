package com.example.shanji.dev.ui.map

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import kotlin.math.roundToInt

internal val hikingRouteColor = Color.rgb(112, 142, 122)
internal val hikingAheadColor = Color.rgb(25, 76, 56)

internal fun hikingFlagBitmap(density: Float, start: Boolean, mirror: Boolean = false): Bitmap =
    hikingSymbol(density, 24) { canvas, paint ->
        if (mirror) canvas.scale(-1f, 1f, 12f, 12f)
        val color = if (start) hikingAheadColor else Color.rgb(165, 68, 60)
        val flag = Path().apply {
            moveTo(6f, 20f)
            lineTo(6f, 3f)
            lineTo(19f, 8.5f)
            lineTo(6f, 14f)
        }
        paint.style = Paint.Style.STROKE
        paint.color = Color.WHITE
        paint.strokeWidth = 3.5f
        canvas.drawPath(flag, paint)
        paint.color = color
        paint.strokeWidth = 1.5f
        canvas.drawPath(flag, paint)
        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        canvas.drawCircle(6f, 20f, 3.6f, paint)
        paint.color = color
        canvas.drawCircle(6f, 20f, 2.3f, paint)
    }

internal fun hikingLocationBitmap(density: Float): Bitmap =
    hikingSymbol(density, 16) { canvas, paint ->
        paint.color = Color.WHITE
        canvas.drawCircle(8f, 8f, 7f, paint)
        paint.color = Color.rgb(36, 109, 156)
        canvas.drawCircle(8f, 8f, 5f, paint)
    }

internal fun hikingAheadBitmap(density: Float, bearing: Float): Bitmap =
    hikingSymbol(density, 16) { canvas, paint ->
        canvas.rotate(bearing, 8f, 8f)
        paint.color = hikingAheadColor
        canvas.drawCircle(8f, 8f, 7f, paint)
        paint.color = Color.WHITE
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.8f
        canvas.drawPath(Path().apply {
            moveTo(4.5f, 9.5f)
            lineTo(8f, 6f)
            lineTo(11.5f, 9.5f)
        }, paint)
    }

private fun hikingSymbol(density: Float, size: Int, draw: (Canvas, Paint) -> Unit): Bitmap {
    val pixels = (size * density).roundToInt().coerceAtLeast(1)
    return Bitmap.createBitmap(pixels, pixels, Bitmap.Config.ARGB_8888).also {
        val canvas = Canvas(it)
        val scale = pixels.toFloat() / size
        canvas.scale(scale, scale)
        draw(canvas, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        })
    }
}
