package com.example.shanji.dev.ui

import kotlin.math.min

/** Display-only transform; dimensions refer to the oriented, bounded bitmap. */
internal data class PhotoViewTransform(val scale: Float = 1f, val x: Float = 0f, val y: Float = 0f) {
    fun update(zoom: Float, panX: Float, panY: Float, viewportWidth: Float,
        viewportHeight: Float, imageWidth: Float, imageHeight: Float): PhotoViewTransform {
        if (listOf(zoom, panX, panY, viewportWidth, viewportHeight, imageWidth, imageHeight)
                .any { !it.isFinite() } || zoom <= 0f) return this
        if (viewportWidth <= 0f || viewportHeight <= 0f || imageWidth <= 0f || imageHeight <= 0f)
            return PhotoViewTransform()
        val nextScale = (scale.toDouble() * zoom).coerceIn(1.0, 4.0).toFloat()
        val fit = min(viewportWidth / imageWidth, viewportHeight / imageHeight)
        val maxX = ((imageWidth * fit * nextScale - viewportWidth) / 2f).coerceAtLeast(0f)
        val maxY = ((imageHeight * fit * nextScale - viewportHeight) / 2f).coerceAtLeast(0f)
        val ratio = nextScale / scale
        return PhotoViewTransform(nextScale,
            if (maxX == 0f) 0f else (x.toDouble() * ratio + panX).coerceIn(-maxX.toDouble(), maxX.toDouble()).toFloat(),
            if (maxY == 0f) 0f else (y.toDouble() * ratio + panY).coerceIn(-maxY.toDouble(), maxY.toDouble()).toFloat())
    }
}
