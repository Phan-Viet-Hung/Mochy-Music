// turns the flat energy x brightness map into a tilted neon city, with height and depth so it can be orbited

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
 * Projects city coordinates into the canvas. [x] and [y] run across the ground, [z] is height above it.
 * Roll turns the city on the spot, yaw looks around it, and pitch raises the camera: at a high pitch the
 * ground opens up, at a low pitch the towers stand against the horizon and the lower decks come forward.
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
        // roll around the vertical axis, on the ground plane
        val x1 = x * cosRoll - y * sinRoll
        val y1 = x * sinRoll + y * cosRoll
        // pitch: the ground folds up, height stands up the screen
        val up = y1 * sinPitch + z * cosPitch
        val depthAxis = z * sinPitch - y1 * cosPitch
        // yaw: turn the whole city, height staying vertical
        val x2 = x1 * cosYaw + depthAxis * sinYaw
        val depth = -x1 * sinYaw + depthAxis * cosYaw
        val perspective = (1f / (1f - depth * 0.18f)).coerceIn(0.55f, 1.8f)
        val scale = baseScale * perspective
        return VibeProjected(
            position = Offset(viewCenter.x + x2 * scale, viewCenter.y - up * scale),
            depth = depth,
            scale = perspective,
        )
    }
}
