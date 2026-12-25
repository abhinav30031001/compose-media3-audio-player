package com.ytmusic.clone.ui.components

import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlin.math.roundToInt

private const val BLOB_TEX_SIZE = 128

private fun createGlowBlobBitmap(color: Color, midAlpha: Float): ImageBitmap {
    val bmp = Bitmap.createBitmap(BLOB_TEX_SIZE, BLOB_TEX_SIZE, Bitmap.Config.ARGB_8888)
    val canvas = AndroidCanvas(bmp)
    val c = BLOB_TEX_SIZE / 2f
    val cInt = color.toArgb()
    val midInt = color.copy(alpha = midAlpha).toArgb()
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = RadialGradient(
            c, c, c,
            intArrayOf(cInt, midInt, android.graphics.Color.TRANSPARENT),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
    }
    canvas.drawCircle(c, c, c, paint)
    return bmp.asImageBitmap()
}

/**
 * Static ambient artwork glow backdrop (0 continuous animation frames, minimal GPU fill-rate).
 * Keeps the exact signature so FullPlayerSheet and LyricsPanel remain unchanged.
 */
@Composable
fun AnimatedLiquidArtworkBackground(
    accentColor: Color,
    modifier: Modifier = Modifier,
    @Suppress("UNUSED_PARAMETER") isPlaying: Boolean = true
) {
    // Quantize accent color slightly so smooth animateColorAsState transitions don't rebuild bitmaps per frame
    val quantizedColor = remember(
        (accentColor.red * 32).roundToInt(),
        (accentColor.green * 32).roundToInt(),
        (accentColor.blue * 32).roundToInt()
    ) { accentColor }

    val blobs = remember(quantizedColor) {
        val color1 = quantizedColor.copy(alpha = 0.85f)
        val hsv = FloatArray(3)
        android.graphics.Color.RGBToHSV(
            (quantizedColor.red * 255).toInt(),
            (quantizedColor.green * 255).toInt(),
            (quantizedColor.blue * 255).toInt(),
            hsv
        )
        hsv[0] = (hsv[0] + 45f) % 360f
        val color2 = Color(android.graphics.Color.HSVToColor(hsv)).copy(alpha = 0.72f)

        Pair(
            createGlowBlobBitmap(color1, 0.38f),
            createGlowBlobBitmap(color2, 0.28f)
        )
    }

    val vignetteBrush = remember {
        Brush.verticalGradient(
            0.0f to Color.Black.copy(alpha = 0.10f),
            0.50f to Color.Black.copy(alpha = 0.35f),
            0.85f to Color.Black.copy(alpha = 0.65f),
            1.0f to Color(0xFF0A0A0A).copy(alpha = 0.85f)
        )
    }

    Canvas(modifier = modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height

        drawRect(color = Color(0xFF0A0A0A))

        val cx1 = w * 0.3125f
        val cy1 = h * 0.30f
        val r1 = w * 0.90f
        val d1 = (r1 * 2f).roundToInt().coerceAtLeast(1)
        drawImage(
            image = blobs.first,
            dstOffset = IntOffset((cx1 - r1).roundToInt(), (cy1 - r1).roundToInt()),
            dstSize = IntSize(d1, d1)
        )

        val cx2 = w * 0.55f
        val cy2 = h * 0.475f
        val r2 = w * 0.9775f
        val d2 = (r2 * 2f).roundToInt().coerceAtLeast(1)
        drawImage(
            image = blobs.second,
            dstOffset = IntOffset((cx2 - r2).roundToInt(), (cy2 - r2).roundToInt()),
            dstSize = IntSize(d2, d2)
        )

        drawRect(brush = vignetteBrush)
    }
}
