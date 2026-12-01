package com.example.shanji.dev.ui.map

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path

/** A north-pointing travel arrow rotated in the bitmap, independent of SDK rotation conventions. */
internal fun recordingPositionBitmap(density: Float, bearing: Float?, showNorth: Boolean = false): Bitmap {
    if (showNorth) return recordingCompassBitmap(density, bearing)
    val size = (28 * density).toInt().coerceAtLeast(28)
    return Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also { bitmap ->
        val canvas = Canvas(bitmap)
        canvas.scale(size / 40f, size / 40f)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = Color.WHITE
        canvas.drawCircle(20f, 20f, 18f, paint)
        paint.color = Color.rgb(24, 91, 66)
        canvas.drawCircle(20f, 20f, 15f, paint)
        paint.color = Color.WHITE
        if (bearing == null) canvas.drawCircle(20f, 20f, 5f, paint)
        else {
            canvas.rotate(bearing, 20f, 20f)
            canvas.drawPath(Path().apply {
                moveTo(20f, 8f); lineTo(29f, 29f); lineTo(20f, 25f); lineTo(11f, 29f); close()
            }, paint)
        }
    }
}

/** The recording map stays north-up. Only the phone-heading arrow rotates within this marker. */
private fun recordingCompassBitmap(density: Float, bearing: Float?): Bitmap {
    val size = (66 * density).toInt().coerceAtLeast(66)
    return Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also { bitmap ->
        val canvas = Canvas(bitmap)
        canvas.scale(size / 66f, size / 66f)
        canvas.translate(33f, 33f)
        val green = Color.rgb(24, 91, 66)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1f
            color = Color.argb(145, 24, 91, 66)
            pathEffect = DashPathEffect(floatArrayOf(2f, 2.5f), 0f)
        }
        canvas.drawArc(-24f, -24f, 24f, 24f, -73f, 326f, false, paint)
        paint.pathEffect = null
        canvas.drawLine(-26f, 0f, -22f, 0f, paint)
        canvas.drawLine(22f, 0f, 26f, 0f, paint)
        canvas.drawLine(0f, 22f, 0f, 26f, paint)
        paint.textAlign = Paint.Align.CENTER
        paint.textSize = 11f
        paint.typeface = android.graphics.Typeface.DEFAULT_BOLD
        paint.color = Color.WHITE
        paint.strokeWidth = 2.5f
        canvas.drawText("N", 0f, -20f, paint)
        paint.style = Paint.Style.FILL
        paint.color = Color.rgb(163, 57, 49)
        canvas.drawText("N", 0f, -20f, paint)

        if (bearing == null) {
            paint.color = Color.WHITE
            canvas.drawCircle(0f, 0f, 4f, paint)
            paint.color = green
            canvas.drawCircle(0f, 0f, 2.6f, paint)
        } else {
            canvas.rotate(bearing)
            val arrow = Path().apply {
                moveTo(0f, -7f)
                lineTo(5.5f, 6f)
                lineTo(0f, 3.5f)
                lineTo(-5.5f, 6f)
                close()
            }
            paint.style = Paint.Style.FILL_AND_STROKE
            paint.strokeJoin = Paint.Join.ROUND
            paint.strokeWidth = 2f
            paint.color = Color.WHITE
            canvas.drawPath(arrow, paint)
            paint.style = Paint.Style.FILL
            paint.color = green
            canvas.drawPath(arrow, paint)
        }
    }
}
