package com.ytmusic.clone.ui.components

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.TweenSpec
import androidx.compose.animation.core.tween

/**
 * v7.68: settle motion for the player panel and the queue.
 *
 * A spring has a long, creeping tail (several slow frames at the very end) which read as a jerk after
 * a fast approach. A fixed-duration eased tween ends exactly on time with a smooth, monotonic slow-down,
 * like the official app (Material 3 "emphasized" curves).
 */
object PanelMotion {
    /** Release from rest / slow release: gentle start, long soft landing. */
    val Emphasized = CubicBezierEasing(0.2f, 0f, 0f, 1f)

    /** Release with finger momentum: starts fast (keeps the momentum), lands softly. */
    val Decelerate = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)

    /** [distance] = remaining fraction of the travel (0..1). */
    fun durationMs(distance: Float, fling: Boolean): Int {
        val d = distance.coerceIn(0f, 1f)
        val ms = if (fling) 200f + 160f * d else 300f + 160f * d
        return ms.toInt().coerceAtLeast(120)
    }

    /** [towardVelocity] = finger speed toward the target, in fractions of the travel per second. */
    fun spec(distance: Float, towardVelocity: Float): TweenSpec<Float> {
        val fling = towardVelocity > 1.5f
        return tween(durationMs(distance, fling), easing = if (fling) Decelerate else Emphasized)
    }
}
