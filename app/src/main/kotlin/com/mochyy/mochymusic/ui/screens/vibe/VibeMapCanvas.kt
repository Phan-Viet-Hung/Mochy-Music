// the map itself: a single canvas of neon stars, with pinch zoom, pan, tap selection and a camera that glides between regions

package com.mochyy.mochymusic.ui.screens.vibe

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mochyy.mochymusic.R
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

internal const val VibeMapBaseRadius = 0.44f
private const val MinZoom = 0.85f
private const val MaxZoom = 4.5f

@Stable
class VibeCameraState {
    var zoom by mutableFloatStateOf(1f)
    var pan by mutableStateOf(Offset.Zero)
    var bounds by mutableStateOf(Size.Zero)
    private var flyJob: Job? = null

    fun onSize(size: Size) {
        bounds = size
    }

    fun transform(zoomChange: Float, panChange: Offset) {
        flyJob?.cancel()
        zoom = (zoom * zoomChange).coerceIn(MinZoom, MaxZoom)
        pan = clampPan(pan + panChange, zoom)
    }

    fun flyTo(scope: kotlinx.coroutines.CoroutineScope, targetZoom: Float, targetPan: Offset) {
        val nextZoom = targetZoom.coerceIn(MinZoom, MaxZoom)
        val nextPan = clampPan(targetPan, nextZoom)
        val startZoom = zoom
        val startPan = pan
        flyJob?.cancel()
        flyJob = scope.launch {
            animate(
                initialValue = 0f,
                targetValue = 1f,
                animationSpec = spring(dampingRatio = 0.82f, stiffness = Spring.StiffnessLow),
            ) { fraction, _ ->
                zoom = startZoom + (nextZoom - startZoom) * fraction
                pan = startPan + (nextPan - startPan) * fraction
            }
        }
    }

    fun flyToMood(scope: kotlinx.coroutines.CoroutineScope, mood: VibeMood) {
        val radius = mapRadius()
        val targetZoom = 1.8f
        val center = mood.center()
        flyTo(
            scope,
            targetZoom,
            Offset(
                x = -center.x * radius * targetZoom,
                y = center.y * radius * targetZoom,
            ),
        )
    }

    fun reset(scope: kotlinx.coroutines.CoroutineScope) = flyTo(scope, 1f, Offset.Zero)

    fun mapRadius(): Float {
        if (bounds.width <= 0f || bounds.height <= 0f) return 1f
        return min(bounds.width, bounds.height) * VibeMapBaseRadius
    }

    fun clampPan(raw: Offset, zoomValue: Float): Offset {
        if (bounds.width <= 0f || bounds.height <= 0f) return raw
        val max = mapRadius() * zoomValue * 0.96f
        return Offset(raw.x.coerceIn(-max, max), raw.y.coerceIn(-max, max))
    }
}

@Composable
fun VibeMapCanvas(
    stars: List<VibeStar>,
    selectedMood: VibeMood?,
    selectedSongId: String?,
    camera: VibeCameraState,
    onSelect: (VibeStar?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val currentSelect by rememberUpdatedState(onSelect)
    val currentStars by rememberUpdatedState(stars)
    val tapRadius = with(LocalDensity.current) { 26.dp.toPx() }
    val edges = remember(stars) { buildVibeEdges(stars) }
    val ordered = remember(stars, selectedSongId) {
        if (selectedSongId == null) stars else stars.sortedBy { if (it.song.id == selectedSongId) 1 else 0 }
    }
    val dust = remember {
        val random = Random(96)
        List(74) {
            DustStar(
                x = random.nextFloat(),
                y = random.nextFloat(),
                radius = 0.4f + random.nextFloat() * 1.4f,
                phase = random.nextFloat() * (2f * PI.toFloat()),
                speed = 0.5f + random.nextFloat() * 0.9f,
            )
        }
    }
    val time = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) {
        var previous = 0L
        while (true) {
            androidx.compose.runtime.withFrameNanos { nanos ->
                val delta = if (previous == 0L) 0f else (nanos - previous) / 1_000_000_000f
                previous = nanos
                time.floatValue += delta
            }
        }
    }
    val transformState = rememberTransformableState { zoomChange, panChange, _ ->
        camera.transform(zoomChange, panChange)
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .onSizeChanged { camera.onSize(Size(it.width.toFloat(), it.height.toFloat())) },
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .transformable(transformState)
                .pointerInput(Unit) {
                    detectTapGestures(
                        onDoubleTap = { camera.reset(scope) },
                        onTap = { tap ->
                            val width = size.width.toFloat()
                            val height = size.height.toFloat()
                            val radius = min(width, height) * VibeMapBaseRadius
                            val center = Offset(width / 2f + camera.pan.x, height / 2f + camera.pan.y)
                            var best: VibeStar? = null
                            var bestDistance = tapRadius
                            for (star in currentStars) {
                                val position = Offset(
                                    center.x + star.x * radius * camera.zoom,
                                    center.y - star.y * radius * camera.zoom,
                                )
                                val distance = (position - tap).getDistance()
                                if (distance < bestDistance) {
                                    bestDistance = distance
                                    best = star
                                }
                            }
                            currentSelect(best)
                        },
                    )
                },
        ) {
            val width = size.width
            val height = size.height
            if (width <= 0f || height <= 0f) return@Canvas
            val now = time.floatValue
            val radius = min(width, height) * VibeMapBaseRadius
            val viewCenter = Offset(width / 2f + camera.pan.x, height / 2f + camera.pan.y)
            val zoom = camera.zoom

            drawRect(Color(0xFF05030E))

            // slow aurora blobs behind the constellation
            val blobOne = Offset(
                width * (0.24f + 0.05f * sin(now * 0.17f)),
                height * (0.24f + 0.04f * cos(now * 0.21f)),
            )
            val blobTwo = Offset(
                width * (0.78f + 0.04f * cos(now * 0.14f)),
                height * (0.72f + 0.05f * sin(now * 0.19f)),
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(Color(0xFF4423A8).copy(alpha = 0.34f), Color.Transparent),
                    center = blobOne,
                    radius = width * 0.62f,
                ),
                radius = width * 0.62f,
                center = blobOne,
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(Color(0xFF8F1F63).copy(alpha = 0.24f), Color.Transparent),
                    center = blobTwo,
                    radius = width * 0.55f,
                ),
                radius = width * 0.55f,
                center = blobTwo,
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(Color(0xFF103A6B).copy(alpha = 0.34f), Color.Transparent),
                    center = viewCenter,
                    radius = radius * 1.15f,
                ),
                radius = radius * 1.15f,
                center = viewCenter,
            )

            for (star in dust) {
                val twinkle = 0.5f + 0.5f * sin(now * star.speed + star.phase)
                drawCircle(
                    color = Color.White.copy(alpha = 0.06f + 0.16f * twinkle),
                    radius = star.radius,
                    center = Offset(star.x * width, star.y * height),
                )
            }

            // rings and the two axes, quiet enough not to read as a chart
            for (ring in 1..3) {
                drawCircle(
                    color = Color.White.copy(alpha = 0.035f),
                    radius = radius * zoom * ring / 3f,
                    center = viewCenter,
                    style = Stroke(1.dp.toPx()),
                )
            }
            drawLine(
                color = Color.White.copy(alpha = 0.045f),
                start = Offset(viewCenter.x - radius * zoom, viewCenter.y),
                end = Offset(viewCenter.x + radius * zoom, viewCenter.y),
                strokeWidth = 1.dp.toPx(),
            )
            drawLine(
                color = Color.White.copy(alpha = 0.045f),
                start = Offset(viewCenter.x, viewCenter.y - radius * zoom),
                end = Offset(viewCenter.x, viewCenter.y + radius * zoom),
                strokeWidth = 1.dp.toPx(),
            )

            // constellation lines, and the selected star's own web lit brighter
            for ((a, b) in edges) {
                val ax = viewCenter.x + a.x * radius * zoom
                val ay = viewCenter.y - a.y * radius * zoom
                val bx = viewCenter.x + b.x * radius * zoom
                val by = viewCenter.y - b.y * radius * zoom
                if (ax < -60f || ax > width + 60f || ay < -60f || ay > height + 60f) continue
                if (bx < -60f || bx > width + 60f || by < -60f || by > height + 60f) continue
                val lit = selectedSongId != null && (a.song.id == selectedSongId || b.song.id == selectedSongId)
                val focus = selectedMood == null || (a.mood == selectedMood && b.mood == selectedMood)
                drawLine(
                    color = lerp(a.color, b.color, 0.5f).copy(alpha = if (lit) 0.42f else if (focus) 0.11f else 0.03f),
                    start = Offset(ax, ay),
                    end = Offset(bx, by),
                    strokeWidth = if (lit) 1.2.dp.toPx() else 0.7.dp.toPx(),
                    cap = StrokeCap.Round,
                )
            }

            for (star in ordered) {
                val x = viewCenter.x + star.x * radius * zoom
                val y = viewCenter.y - star.y * radius * zoom
                if (x < -50f || x > width + 50f || y < -50f || y > height + 50f) continue
                val focus = selectedMood == null || star.mood == selectedMood
                val alpha = if (focus) 1f else 0.10f
                val phase = (star.song.id.hashCode() and 0xFF) / 255f * (2f * PI.toFloat())
                val pulse = 0.86f + 0.14f * sin(now * 1.15f + phase)
                val baseRadius = star.radius.dp.toPx() * (0.9f + 0.16f * (zoom - 1f).coerceIn(0f, 1.4f))
                val selected = star.song.id == selectedSongId
                val center = Offset(x, y)

                if (selected) {
                    drawCircle(
                        color = star.color.copy(alpha = 0.16f * pulse),
                        radius = baseRadius * 5.2f,
                        center = center,
                    )
                }
                drawCircle(
                    color = star.color.copy(alpha = 0.10f * alpha * pulse),
                    radius = baseRadius * 3.4f,
                    center = center,
                )
                drawCircle(
                    color = star.color.copy(alpha = 0.24f * alpha * pulse),
                    radius = baseRadius * 1.9f,
                    center = center,
                )
                drawCircle(
                    color = star.color.copy(alpha = 0.94f * alpha),
                    radius = baseRadius,
                    center = center,
                )
                drawCircle(
                    color = Color.White.copy(alpha = 0.62f * alpha),
                    radius = baseRadius * 0.34f,
                    center = center,
                )
                if (star.liked) {
                    drawCircle(
                        color = Color.White.copy(alpha = 0.52f * alpha),
                        radius = baseRadius * 0.52f,
                        center = center,
                        style = Stroke(0.8.dp.toPx()),
                    )
                }
                if (selected) {
                    val ring = baseRadius * 2.7f + (1.2f + 1.6f * pulse)
                    drawCircle(
                        color = Color.White.copy(alpha = 0.82f),
                        radius = ring,
                        center = center,
                        style = Stroke(1.3.dp.toPx()),
                    )
                }
            }
        }

        // corner names, so the empty quadrants still read as places
        if (selectedMood == null) {
            CornerLabel(
                text = stringResource(R.string.vibemap_dreamy),
                color = VibeMood.DREAMY.accent(),
                modifier = Modifier.align(Alignment.TopStart).padding(start = 18.dp, top = 14.dp),
            )
            CornerLabel(
                text = stringResource(R.string.vibemap_blaze),
                color = VibeMood.BLAZE.accent(),
                modifier = Modifier.align(Alignment.TopEnd).padding(end = 18.dp, top = 14.dp),
            )
            CornerLabel(
                text = stringResource(R.string.vibemap_deep),
                color = VibeMood.DEEP.accent(),
                modifier = Modifier.align(Alignment.BottomStart).padding(start = 18.dp, bottom = 14.dp),
            )
            CornerLabel(
                text = stringResource(R.string.vibemap_underground),
                color = VibeMood.UNDERGROUND.accent(),
                modifier = Modifier.align(Alignment.BottomEnd).padding(end = 18.dp, bottom = 14.dp),
            )
        }

        Text(
            text = stringResource(R.string.vibemap_axis_energy),
            color = Color.White.copy(alpha = 0.26f),
            fontSize = 9.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.6.sp,
            modifier = Modifier.align(Alignment.BottomCenter).offset(y = (-2).dp),
        )
    }
}

@Composable
private fun CornerLabel(text: String, color: Color, modifier: Modifier = Modifier) {
    Text(
        text = text.uppercase(),
        color = color.copy(alpha = 0.52f),
        fontSize = 9.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 1.2.sp,
        modifier = modifier,
    )
}

private class DustStar(
    val x: Float,
    val y: Float,
    val radius: Float,
    val phase: Float,
    val speed: Float,
)
