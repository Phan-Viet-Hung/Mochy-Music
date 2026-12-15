// the map itself: a 3D sky of neon stars, with pinch zoom, pan, twist/3D rotation, tap selection and a camera that glides between regions

package com.mochyy.mochymusic.ui.screens.vibe

import android.graphics.Paint as AndroidPaint
import android.graphics.Typeface
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateRotation
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mochyy.mochymusic.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

internal const val VibeMapBaseRadius = 0.44f
internal const val VibeInfoZoom = 1.75f
internal const val VibeLyricsZoom = 2.8f
private const val VibeMoodZoom = 2.05f
private const val MinZoom = 0.85f
private const val MaxZoom = 4.5f
private const val DefaultYaw = -0.22f
private const val DefaultPitch = 0.40f
private const val DefaultRoll = 0f
private const val MinPitch = -0.18f
private const val MaxPitch = 0.95f

@Stable
class VibeCameraState {
    var zoom by mutableFloatStateOf(1f)
    var pan by mutableStateOf(Offset.Zero)
    var yaw by mutableFloatStateOf(DefaultYaw)
    var pitch by mutableFloatStateOf(DefaultPitch)
    var roll by mutableFloatStateOf(DefaultRoll)
    var bounds by mutableStateOf(Size.Zero)
    private var flyJob: Job? = null

    fun onSize(size: Size) {
        bounds = size
    }

    fun projection(): VibeProjection = VibeProjection(
        viewCenter = Offset(bounds.width / 2f + pan.x, bounds.height / 2f + pan.y),
        radius = mapRadius(),
        zoom = zoom,
        yaw = yaw,
        pitch = pitch,
        roll = roll,
    )

    fun panBy(delta: Offset) {
        flyJob?.cancel()
        pan = clampPan(pan + delta, zoom)
    }

    /** Two fingers: pinch zooms, drag orbits around Y and X, twist rotates around Z. */
    fun transformMulti(zoomChange: Float, panDelta: Offset, rotationDegrees: Float) {
        flyJob?.cancel()
        zoom = (zoom * zoomChange).coerceIn(MinZoom, MaxZoom)
        yaw = wrapAngle(yaw + panDelta.x * 0.0055f)
        pitch = (pitch - panDelta.y * 0.0045f).coerceIn(MinPitch, MaxPitch)
        roll = wrapAngle(roll + Math.toRadians(rotationDegrees.toDouble()).toFloat())
        pan = clampPan(pan, zoom)
    }

    fun flyTo(
        scope: CoroutineScope,
        targetZoom: Float,
        targetPan: Offset,
        targetYaw: Float,
        targetPitch: Float,
        targetRoll: Float,
    ) {
        flyJob?.cancel()
        val nextZoom = targetZoom.coerceIn(MinZoom, MaxZoom)
        val nextPan = clampPan(targetPan, nextZoom)
        val nextPitch = targetPitch.coerceIn(MinPitch, MaxPitch)
        val startZoom = zoom
        val startPan = pan
        val startYaw = yaw
        val startPitch = pitch
        val startRoll = roll
        val yawDelta = shortestAngle(targetYaw - startYaw)
        val rollDelta = shortestAngle(targetRoll - startRoll)
        flyJob = scope.launch {
            animate(
                initialValue = 0f,
                targetValue = 1f,
                animationSpec = spring(dampingRatio = 0.86f, stiffness = Spring.StiffnessLow),
            ) { fraction, _ ->
                zoom = (startZoom + (nextZoom - startZoom) * fraction).coerceIn(MinZoom, MaxZoom)
                pan = startPan + (nextPan - startPan) * fraction
                yaw = wrapAngle(startYaw + yawDelta * fraction)
                pitch = startPitch + (nextPitch - startPitch) * fraction
                roll = wrapAngle(startRoll + rollDelta * fraction)
            }
        }
    }

    fun flyToMood(scope: CoroutineScope, mood: VibeMood) {
        // each region gets a slightly different 3D angle, so flying in turns the map like a little planet
        val targetYaw = when (mood) {
            VibeMood.DEEP -> -0.46f
            VibeMood.DREAMY -> -0.24f
            VibeMood.UNDERGROUND -> 0.24f
            VibeMood.BLAZE -> 0.46f
        }
        val targetPitch = 0.54f
        val targetRoll = 0f
        val center = mood.center()
        val offset = VibeProjection(
            viewCenter = Offset.Zero,
            radius = mapRadius(),
            zoom = VibeMoodZoom,
            yaw = targetYaw,
            pitch = targetPitch,
            roll = targetRoll,
        ).project(center.x, center.y, 0f).position
        flyTo(scope, VibeMoodZoom, Offset(-offset.x, -offset.y), targetYaw, targetPitch, targetRoll)
    }

    fun reset(scope: CoroutineScope) = flyTo(
        scope,
        targetZoom = 1f,
        targetPan = Offset.Zero,
        targetYaw = DefaultYaw,
        targetPitch = DefaultPitch,
        targetRoll = DefaultRoll,
    )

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

private fun shortestAngle(value: Float): Float {
    val full = (2.0 * PI).toFloat()
    var angle = value
    while (angle > PI.toFloat()) angle -= full
    while (angle < -PI.toFloat()) angle += full
    return angle
}

private fun wrapAngle(value: Float): Float = shortestAngle(value)

@Composable
fun VibeMapCanvas(
    stars: List<VibeStar>,
    selectedMood: VibeMood?,
    selectedSongId: String?,
    playingSongId: String?,
    camera: VibeCameraState,
    onSelect: (VibeStar?) -> Unit,
    onSelectMood: (VibeMood) -> Unit,
    onReset: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val currentSelect by rememberUpdatedState(onSelect)
    val currentSelectMood by rememberUpdatedState(onSelectMood)
    val currentReset by rememberUpdatedState(onReset)
    val currentStars by rememberUpdatedState(stars)
    val tapRadius = with(LocalDensity.current) { 26.dp.toPx() }
    val labelSize = with(LocalDensity.current) { 9.sp.toPx() }
    val edges = remember(stars) { buildVibeEdges(stars) }
    val ordered = remember(stars, selectedSongId, camera.yaw, camera.pitch, camera.roll) {
        val depthProjection = VibeProjection(Offset.Zero, 1f, 1f, camera.yaw, camera.pitch, camera.roll)
        val byDepth = stars.sortedBy { depthProjection.project(it.x, it.y, it.z).depth }
        if (selectedSongId == null) {
            byDepth
        } else {
            byDepth.sortedBy { if (it.song.id == selectedSongId) 1 else 0 }
        }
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
    val labelPaint = remember {
        AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
            textAlign = AndroidPaint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
    }
    val dreamyLabel = stringResource(R.string.vibemap_dreamy).uppercase()
    val blazeLabel = stringResource(R.string.vibemap_blaze).uppercase()
    val deepLabel = stringResource(R.string.vibemap_deep).uppercase()
    val undergroundLabel = stringResource(R.string.vibemap_underground).uppercase()
    val axisLegend = stringResource(R.string.vibemap_axes_legend)
    val rotateHint = stringResource(R.string.vibemap_rotate_hint)

    Box(
        modifier = modifier
            .fillMaxSize()
            .onSizeChanged { camera.onSize(Size(it.width.toFloat(), it.height.toFloat())) },
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    val touchSlop = viewConfiguration.touchSlop
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        var singleMoved = false
                        var travelled = Offset.Zero
                        while (true) {
                            val event = awaitPointerEvent()
                            val pressed = event.changes.count { it.pressed }
                            if (pressed == 0) break
                            val zoomChange = event.calculateZoom()
                            val rotationChange = event.calculateRotation()
                            val panChange = event.calculatePan()
                            if (pressed >= 2) {
                                if (zoomChange != 1f || rotationChange != 0f || panChange != Offset.Zero) {
                                    camera.transformMulti(zoomChange, panChange, rotationChange)
                                    event.changes.forEach { it.consume() }
                                }
                            } else {
                                travelled += panChange
                                if (!singleMoved && travelled.getDistance() > touchSlop) singleMoved = true
                                if (singleMoved && panChange != Offset.Zero) {
                                    camera.panBy(panChange)
                                    event.changes.forEach { it.consume() }
                                }
                            }
                        }
                    }
                }
                .pointerInput(Unit) {
                    detectTapGestures(
                        onDoubleTap = { currentReset() },
                        onTap = { tap ->
                            val projection = camera.projection()
                            var best: VibeStar? = null
                            var bestDistance = Float.MAX_VALUE
                            for (star in currentStars) {
                                val projected = projection.project(star.x, star.y, star.z)
                                val distance = (projected.position - tap).getDistance()
                                val hit = tapRadius * projected.scale.coerceIn(0.85f, 1.3f)
                                if (distance < hit && distance < bestDistance) {
                                    bestDistance = distance
                                    best = star
                                }
                            }
                            if (best != null) {
                                currentSelect(best)
                            } else {
                                var moodHit: VibeMood? = null
                                var moodDistance = Float.MAX_VALUE
                                val moodThreshold = camera.mapRadius() * camera.zoom * 0.62f
                                for (mood in VibeMood.entries) {
                                    val center = mood.center()
                                    val projected = projection.project(center.x, center.y, 0f)
                                    val distance = (projected.position - tap).getDistance()
                                    if (distance < moodThreshold && distance < moodDistance) {
                                        moodDistance = distance
                                        moodHit = mood
                                    }
                                }
                                if (moodHit != null) currentSelectMood(moodHit) else currentSelect(null)
                            }
                        },
                    )
                },
        ) {
            val width = size.width
            val height = size.height
            if (width <= 0f || height <= 0f) return@Canvas
            val now = time.floatValue
            val radius = min(width, height) * VibeMapBaseRadius
            val zoom = camera.zoom
            val viewCenter = Offset(width / 2f + camera.pan.x, height / 2f + camera.pan.y)
            val projection = VibeProjection(
                viewCenter = viewCenter,
                radius = radius,
                zoom = zoom,
                yaw = camera.yaw,
                pitch = camera.pitch,
                roll = camera.roll,
            )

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
                    radius = radius * zoom * 1.35f,
                ),
                radius = radius * zoom * 1.35f,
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

            // soft region washes, brightening the selected energy corner
            for (mood in VibeMood.entries) {
                val center = mood.center()
                val projected = projection.project(center.x, center.y, 0f)
                val selected = mood == selectedMood
                val wash = when {
                    selectedMood == null -> 0.10f + 0.02f * sin(now * 0.6f + mood.ordinal)
                    selected -> 0.30f + 0.05f * sin(now * 1.25f)
                    else -> 0.025f
                }
                val glowRadius = radius * zoom * 0.62f * projected.scale
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            mood.accent().copy(alpha = wash),
                            mood.accent().copy(alpha = wash * 0.28f),
                            Color.Transparent,
                        ),
                        center = projected.position,
                        radius = glowRadius,
                    ),
                    radius = glowRadius,
                    center = projected.position,
                )
            }

            // 3D plane rings, projected so they turn into ellipses as the map tilts
            for (ring in 1..3) {
                drawVibeRing(
                    projection = projection,
                    centerX = 0f,
                    centerY = 0f,
                    worldRadius = ring / 3f,
                    color = Color.White.copy(alpha = 0.05f),
                    strokeWidth = 1.dp.toPx(),
                )
            }
            selectedMood?.let { mood ->
                val center = mood.center()
                val pulse = 0.5f + 0.5f * sin(now * 1.4f)
                drawVibeRing(
                    projection = projection,
                    centerX = center.x,
                    centerY = center.y,
                    worldRadius = 0.38f + 0.03f * pulse,
                    color = mood.accent().copy(alpha = 0.26f + 0.14f * pulse),
                    strokeWidth = 1.2.dp.toPx(),
                )
                drawVibeRing(
                    projection = projection,
                    centerX = center.x,
                    centerY = center.y,
                    worldRadius = 0.22f,
                    color = mood.accent().copy(alpha = 0.16f),
                    strokeWidth = 0.8.dp.toPx(),
                )
            }

            // X, Y and Z axes in the same 3D space as the stars
            val axisStroke = 1.1.dp.toPx()
            drawVibeAxis(projection, -1.04f, 0f, 0f, 1.04f, 0f, 0f, Color(0xFF6FE7FF), axisStroke)
            drawVibeAxis(projection, 0f, -1.04f, 0f, 0f, 1.04f, 0f, Color(0xFFB46CFF), axisStroke)
            drawVibeAxis(projection, 0f, 0f, -1.04f, 0f, 0f, 1.04f, Color(0xFFFF6AD5), axisStroke)

            labelPaint.textSize = labelSize
            val axisLabelAlpha = 0.62f
            labelPaint.color = Color(0xFF6FE7FF).copy(alpha = axisLabelAlpha).toArgb()
            val xEnd = projection.project(1.14f, 0f, 0f).position
            drawContext.canvas.nativeCanvas.drawText("X", xEnd.x, xEnd.y + labelSize * 0.35f, labelPaint)
            labelPaint.color = Color(0xFFB46CFF).copy(alpha = axisLabelAlpha).toArgb()
            val yEnd = projection.project(0f, 1.14f, 0f).position
            drawContext.canvas.nativeCanvas.drawText("Y", yEnd.x, yEnd.y + labelSize * 0.35f, labelPaint)
            labelPaint.color = Color(0xFFFF6AD5).copy(alpha = axisLabelAlpha).toArgb()
            val zEnd = projection.project(0f, 0f, 1.14f).position
            drawContext.canvas.nativeCanvas.drawText("Z", zEnd.x, zEnd.y + labelSize * 0.35f, labelPaint)

            // corner names fade out as the map zooms in
            val cornerAlpha = ((1.5f - zoom) / 0.45f).coerceIn(0f, 1f) * 0.55f
            if (cornerAlpha > 0.02f) {
                val margin = 16.dp.toPx()
                val corners = listOf(
                    Triple(-0.80f, 0.80f, VibeMood.DREAMY),
                    Triple(0.80f, 0.80f, VibeMood.BLAZE),
                    Triple(-0.80f, -0.80f, VibeMood.DEEP),
                    Triple(0.80f, -0.80f, VibeMood.UNDERGROUND),
                )
                for ((cx, cy, mood) in corners) {
                    val p = projection.project(cx, cy, 0f).position
                    if (p.x < -margin || p.x > width + margin || p.y < -margin || p.y > height + margin) continue
                    val text = when (mood) {
                        VibeMood.DREAMY -> dreamyLabel
                        VibeMood.BLAZE -> blazeLabel
                        VibeMood.DEEP -> deepLabel
                        VibeMood.UNDERGROUND -> undergroundLabel
                    }
                    labelPaint.color = mood.accent().copy(alpha = cornerAlpha).toArgb()
                    drawContext.canvas.nativeCanvas.drawText(text, p.x, p.y + labelSize * 0.35f, labelPaint)
                }
            }

            // constellation lines, and the selected star's own web lit brighter
            for ((a, b) in edges) {
                val pa = projection.project(a.x, a.y, a.z)
                val pb = projection.project(b.x, b.y, b.z)
                val ax = pa.position.x
                val ay = pa.position.y
                val bx = pb.position.x
                val by = pb.position.y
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
                val projected = projection.project(star.x, star.y, star.z)
                val x = projected.position.x
                val y = projected.position.y
                if (x < -50f || x > width + 50f || y < -50f || y > height + 50f) continue
                val focus = selectedMood == null || star.mood == selectedMood
                val alpha = if (focus) 1f else 0.10f
                val phase = (star.song.id.hashCode() and 0xFF) / 255f * (2f * PI.toFloat())
                val pulse = 0.86f + 0.14f * sin(now * 1.15f + phase)
                val depthScale = projected.scale.coerceIn(0.82f, 1.32f)
                val baseRadius = star.radius.dp.toPx() * (0.9f + 0.16f * (zoom - 1f).coerceIn(0f, 1.4f)) * depthScale
                val selected = star.song.id == selectedSongId
                val playing = star.song.id == playingSongId
                val center = Offset(x, y)

                if (playing) {
                    val live = 0.5f + 0.5f * sin(now * 2.6f + phase)
                    drawCircle(
                        color = Color(0xFF8FE9FF).copy(alpha = 0.18f * alpha * (0.55f + 0.45f * live)),
                        radius = baseRadius * (5.2f + live * 1.6f),
                        center = center,
                    )
                    drawCircle(
                        color = Color.White.copy(alpha = 0.82f * alpha),
                        radius = baseRadius * (2.8f + live * 0.8f),
                        center = center,
                        style = Stroke(1.3.dp.toPx()),
                    )
                }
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

        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(horizontal = 14.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = axisLegend.uppercase(),
                color = Color.White.copy(alpha = 0.26f),
                fontSize = 8.5.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.1.sp,
            )
            Spacer(Modifier.height(4.dp))
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xFF0C0B1E).copy(alpha = 0.72f))
                    .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(14.dp))
                    .padding(horizontal = 12.dp, vertical = 5.dp),
            ) {
                Text(
                    text = rotateHint,
                    color = Color.White.copy(alpha = 0.62f),
                    fontSize = 9.5.sp,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

private fun DrawScope.drawVibeRing(
    projection: VibeProjection,
    centerX: Float,
    centerY: Float,
    worldRadius: Float,
    color: Color,
    strokeWidth: Float,
) {
    val segments = 72
    val path = Path()
    val full = (2f * PI.toFloat())
    for (i in 0..segments) {
        val angle = i.toFloat() / segments * full
        val projected = projection.project(
            centerX + cos(angle) * worldRadius,
            centerY + sin(angle) * worldRadius,
            0f,
        )
        if (i == 0) path.moveTo(projected.position.x, projected.position.y)
        else path.lineTo(projected.position.x, projected.position.y)
    }
    drawPath(path = path, color = color, style = Stroke(strokeWidth))
}

private fun DrawScope.drawVibeAxis(
    projection: VibeProjection,
    x1: Float,
    y1: Float,
    z1: Float,
    x2: Float,
    y2: Float,
    z2: Float,
    color: Color,
    strokeWidth: Float,
) {
    val start = projection.project(x1, y1, z1).position
    val end = projection.project(x2, y2, z2).position
    drawLine(color.copy(alpha = 0.05f), start, end, strokeWidth * 3.2f, cap = StrokeCap.Round)
    drawLine(color.copy(alpha = 0.20f), start, end, strokeWidth, cap = StrokeCap.Round)
    drawCircle(color.copy(alpha = 0.55f), strokeWidth * 1.5f, end)
}

private class DustStar(
    val x: Float,
    val y: Float,
    val radius: Float,
    val phase: Float,
    val speed: Float,
)
