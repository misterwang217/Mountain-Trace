package com.example.shanji.dev.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp

/** Decorative brand artwork; neighbouring text supplies its meaning. */
@Composable
internal fun MountainArtwork(modifier: Modifier, landscape: Boolean = false) {
    val color = MaterialTheme.colorScheme.primary
    Canvas(modifier) {
        fun point(x: Float, y: Float) = Offset(size.width * x, size.height * y)
        if (!landscape) {
            // Two offset ridgelines, rounded strokes and an open valley at small sizes.
            drawPath(Path().apply {
                moveTo(size.width*.10f,size.height*.74f)
                lineTo(size.width*.40f,size.height*.25f)
                lineTo(size.width*.61f,size.height*.60f)
            },color,style=Stroke(2.4.dp.toPx(),cap=StrokeCap.Round,join=StrokeJoin.Round))
            drawPath(Path().apply {
                moveTo(size.width*.49f,size.height*.73f)
                lineTo(size.width*.68f,size.height*.42f)
                lineTo(size.width*.90f,size.height*.74f)
            },color.copy(alpha=.72f),style=Stroke(2.4.dp.toPx(),cap=StrokeCap.Round,join=StrokeJoin.Round))
            return@Canvas
        }
        val mountain = Path().apply {
            moveTo(size.width * .08f, size.height * .76f)
            lineTo(size.width * .38f, size.height * .16f)
            lineTo(size.width * .53f, size.height * .44f)
            lineTo(size.width * .64f, size.height * .32f)
            lineTo(size.width * .94f, size.height * .79f)
        }
        drawPath(mountain, color, style = Stroke(if (landscape) 1.3.dp.toPx() else 2.8.dp.toPx()))
        if (landscape) {
            drawLine(color, point(.38f,.16f), point(.46f,.66f), 1.dp.toPx())
            drawLine(color, point(.38f,.16f), point(.29f,.48f), 1.dp.toPx())
            drawCircle(color, size.height * .055f, point(.66f,.13f), style = Stroke(1.dp.toPx()))
            listOf(.12f,.20f,.82f,.89f).forEach { x ->
                val tree = Path().apply {
                    moveTo(size.width*x,size.height*.52f)
                    lineTo(size.width*(x-.035f),size.height*.82f)
                    lineTo(size.width*(x+.035f),size.height*.82f); close()
                }
                drawPath(tree,color)
                drawLine(color,point(x,.8f),point(x,.9f),1.dp.toPx())
            }
            drawPath(Path().apply {
                moveTo(0f,size.height*.9f)
                cubicTo(size.width*.3f,size.height*.83f,size.width*.55f,size.height*1.02f,size.width,size.height*.91f)
            },color.copy(alpha=.55f),style=Stroke(1.dp.toPx()))
        }
    }
}

@Composable
internal fun CommunityEntryIcon(modifier: Modifier) {
    val color = MaterialTheme.colorScheme.primary
    Canvas(modifier) {
        val stroke = 1.5.dp.toPx()
        drawCircle(color, size.width*.13f, Offset(size.width*.38f,size.height*.28f), style=Stroke(stroke))
        drawCircle(color, size.width*.10f, Offset(size.width*.77f,size.height*.35f), style=Stroke(stroke))
        drawPath(Path().apply {
            moveTo(size.width*.09f,size.height*.85f)
            cubicTo(size.width*.09f,size.height*.48f,size.width*.65f,size.height*.48f,size.width*.65f,size.height*.85f)
            close()
        },color,style=Stroke(stroke,join=StrokeJoin.Round))
        drawPath(Path().apply {
            moveTo(size.width*.73f,size.height*.57f)
            cubicTo(size.width*.89f,size.height*.55f,size.width*.96f,size.height*.70f,size.width*.96f,size.height*.85f)
            lineTo(size.width*.76f,size.height*.85f)
        },color,style=Stroke(stroke,cap=StrokeCap.Round))
    }
}
