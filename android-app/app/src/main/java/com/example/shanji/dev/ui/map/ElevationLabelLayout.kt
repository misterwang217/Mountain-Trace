package com.example.shanji.dev.ui.map

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import kotlin.math.ceil

internal data class ElevationLabelBox(val left: Float, val top: Float, val width: Float, val height: Float) {
    fun overlaps(other: ElevationLabelBox, gap: Float): Boolean =
        left < other.left + other.width + gap && left + width + gap > other.left &&
            top < other.top + other.height + gap && top + height + gap > other.top
}

/** Selection is placed first. Offscreen anchors and labels with no clear space stay hidden. */
internal fun placeElevationLabel(x: Float, y: Float, width: Float, height: Float,
    viewportWidth: Float, viewportHeight: Float, gap: Float,
    occupied: List<ElevationLabelBox>): ElevationLabelBox? {
    if (viewportWidth <= 0 || viewportHeight <= 0 || width > viewportWidth || height > viewportHeight ||
        x !in 0f..viewportWidth || y !in 0f..viewportHeight) return null
    val left = (x - width / 2).coerceIn(0f, viewportWidth - width)
    return listOf(y - height - gap, y + gap, y - 2 * height - 2 * gap, y + height + 2 * gap)
        .map { ElevationLabelBox(left, it.coerceIn(0f, viewportHeight - height), width, height) }
        .firstOrNull { box -> occupied.none { box.overlaps(it, gap) } }
}

/** Explicit line rasterization avoids SDK Text flattening the newline into one long label. */
internal fun elevationLabelBitmap(text: String, scaledDensity: Float, density: Float, maxWidth: Int): Bitmap {
    val rows = text.lines()
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 11f * scaledDensity; color = Color.rgb(24, 42, 34) }
    val padding = 6f * density
    // Fit the complete label even with large system fonts or a narrow embedded map.
    val available = (maxWidth - 2 * padding).coerceAtLeast(1f)
    val measured = rows.maxOf { paint.measureText(it) }.coerceAtLeast(1f)
    if (measured > available) paint.textSize *= available / measured
    val width = ceil(rows.maxOf { paint.measureText(it) } + 2 * padding).toInt().coerceIn(1, maxWidth.coerceAtLeast(1))
    val height = ceil(rows.size * paint.fontSpacing + 2 * padding).toInt().coerceAtLeast(1)
    return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { bitmap ->
        val canvas = Canvas(bitmap)
        val background = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(244, 255, 255, 255) }
        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), 4 * density, 4 * density, background)
        rows.forEachIndexed { index, row ->
            canvas.drawText(row, padding, padding - paint.ascent() + index * paint.fontSpacing, paint)
        }
    }
}
