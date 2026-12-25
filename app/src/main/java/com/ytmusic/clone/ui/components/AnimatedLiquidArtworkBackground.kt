package com.ytmusic.clone.ui.components

import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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

@Composable
fun AnimatedLiquidArtworkBackground(
    accentColor: Color,
    modifier: Modifier = Modifier,
    isPlaying: Boolean = true
) {
    // Truly remove the infinite transition from composition when paused (0 vsync callbacks, 0 redraws).
    if (isPlaying) {
        val infiniteTransition = rememberInfiniteTransition(label = "liquidArtworkMotion")

        val phase1 by infiniteTransition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 10000, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "phase1"
        )

        val phase2 by infiniteTransition.animateFloat(
            initialValue = 1f,
            targetValue = 0f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 14000, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "phase2"
        )

        val pulseScale by infiniteTransition.animateFloat(
            initialValue = 0.90f,
            targetValue = 1.25f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 7000, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "pulseScale"
        )

        LiquidArtworkCanvas(
            accentColor = accentColor,
            phase1 = phase1,
            phase2 = phase2,
            pulseScale = pulseScale,
            modifier = modifier
        )
    } else {
        LiquidArtworkCanvas(
            accentColor = accentColor,
            phase1 = 0.25f,
            phase2 = 0.75f,
            pulseScale = 1.0f,
            modifier = modifier
        )
    }
}

@Composable
private fun LiquidArtworkCanvas(
    accentColor: Color,
    phase1: Float,
    phase2: Float,
    pulseScale: Float,
    modifier: Modifier = Modifier
) {
    // Quantize accent color slightly so smooth animateColorAsState doesn't rebuild bitmaps every frame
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
        val baseHue = hsv[0]
        hsv[0] = (baseHue + 45f) % 360f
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

        // Blob 1: simple GPU-filtered textured quad blit (0 shader rebuilds per frame)
        val cx1 = w * (0.20f + 0.45f * phase1)
        val cy1 = h * (0.15f + 0.20f * phase2)
        val r1 = w * 0.90f * pulseScale
        val d1 = (r1 * 2f).roundToInt().coerceAtLeast(1)
        drawImage(
            image = blobs.first,
            dstOffset = IntOffset((cx1 - r1).roundToInt(), (cy1 - r1).roundToInt()),
            dstSize = IntSize(d1, d1)
        )

        // Blob 2
        val cx2 = w * (0.85f - 0.40f * phase2)
        val cy2 = h * (0.40f + 0.30f * phase1)
        val r2 = w * 0.85f * (2.15f - pulseScale)
        val d2 = (r2 * 2f).roundToInt().coerceAtLeast(1)
        drawImage(
            image = blobs.second,
            dstOffset = IntOffset((cx2 - r2).roundToInt(), (cy2 - r2).roundToInt()),
            dstSize = IntSize(d2, d2)
        )

        drawRect(brush = vignetteBrush)
    }
}
