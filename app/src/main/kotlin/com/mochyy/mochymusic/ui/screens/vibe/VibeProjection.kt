// turns the flat energy x brightness map into a tilted 3D sky, with depth and perspective so it can be rotated

package com.mochyy.mochymusic.ui.screens.vibe

import androidx.compose.ui.geometry.Offset
import kotlin.math.cos
import kotlin.math.sin

data class VibeProjected(
    val position: Offset,
    val depth: Float,
    val scale: Float,
)

/**
 * Projects map coordinates into the canvas. The map turns around Z (twist) first, then tilts around X (pitch)
 * and turns around Y (yaw), so a flat rotation actually moves stars through depth and changes perspective.
 */
class VibeProjection(
    private val viewCenter: Offset,
    private val radius: Float,
    private val zoom: Float,
    yaw: Float,
    pitch: Float,
    roll: Float,
) {
    private val cosRoll = cos(roll)
    private val sinRoll = sin(roll)
    private val cosPitch = cos(pitch)
    private val sinPitch = sin(pitch)
    private val cosYaw = cos(yaw)
    private val sinYaw = sin(yaw)
    private val baseScale = radius * zoom

    fun project(x: Float, y: Float, z: Float): VibeProjected {
        // roll around Z on the map plane
        val x1 = x * cosRoll - y * sinRoll
        val y1 = x * sinRoll + y * cosRoll
        val z1 = z
        // tilt around X
        val y2 = y1 * cosPitch - z1 * sinPitch
        val z2 = y1 * sinPitch + z1 * cosPitch
        val x2 = x1
        // orbit around Y
        val x3 = x2 * cosYaw + z2 * sinYaw
        val y3 = y2
        val z3 = -x2 * sinYaw + z2 * cosYaw
        val perspective = (1f / (1f - z3 * 0.18f)).coerceIn(0.55f, 1.8f)
        val scale = baseScale * perspective
        return VibeProjected(
            position = Offset(viewCenter.x + x3 * scale, viewCenter.y - y3 * scale),
            depth = z3,
            scale = perspective,
        )
    }
}
