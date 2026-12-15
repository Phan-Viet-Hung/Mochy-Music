// the city itself: a floating neon metropolis where every song is a lit tower, every mood a district, and
// little cars run the ring roads; pinch zooms, one finger moves, two fingers orbit and tilt between decks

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
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

internal const val VibeMapBaseRadius = 0.50f
internal const val VibeInfoZoom = 1.75f
internal const val VibeLyricsZoom = 2.8f
private const val VibeMoodZoom = 1.92f
private const val MinZoom = 0.85f
private const val MaxZoom = 4.5f
private const val DefaultYaw = -0.30f
private const val DefaultPitch = 0.54f
private const val DefaultRoll = 0f
private const val MinPitch = 0.08f
private const val MaxPitch = 1.05f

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

    /** Two fingers: pinch zooms, drag orbits around the city, twist spins it on the spot. */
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
        // each district gets its own angle, so flying in swings around the city instead of sliding flat
        val targetYaw = when (mood) {
            VibeMood.DEEP -> -0.46f
            VibeMood.DREAMY -> -0.24f
            VibeMood.UNDERGROUND -> 0.24f
            VibeMood.BLAZE -> 0.46f
        }
        val targetPitch = 0.68f
        val offset = VibeProjection(
            viewCenter = Offset.Zero,
            radius = mapRadius(),
            zoom = VibeMoodZoom,
            yaw = targetYaw,
            pitch = targetPitch,
            roll = 0f,
        ).project(mood.districtX(), mood.districtY(), mood.deckZ()).position
        flyTo(scope, VibeMoodZoom, Offset(-offset.x, -offset.y), targetYaw, targetPitch, 0f)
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

/** Painter's order for a given camera angle: far districts first, and far towers first inside each district. */
private class VibeCityOrder(city: VibeCity, yaw: Float, pitch: Float, roll: Float) {
    private val probe = VibeProjection(Offset.Zero, 1f, 1f, yaw, pitch, roll)
    val districts: List<VibeDistrict> = city.districts.sortedBy { probe.project(it.centerX, it.centerY, it.z).depth }
    val buildings: Map<VibeMood, List<VibeBuilding>> = city.buildings
        .groupBy { it.mood }
        .mapValues { (_, list) -> list.sortedBy { probe.project(it.star.x, it.star.y, it.topZ).depth } }
}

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
    val city = remember(stars) { buildVibeCity(stars) }
    val bridges = remember(stars) { buildVibeEdges(stars) }
    val order = remember(city, camera.yaw, camera.pitch, camera.roll) {
        VibeCityOrder(city, camera.yaw, camera.pitch, camera.roll)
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
    val labels = VibeMood.entries.associateWith { stringResource(it.labelRes).uppercase() }
    val cityLegend = stringResource(R.string.vibemap_city_legend)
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
                                // tap either the light on the roof or the tower under it
                                val roof = projection.project(star.x, star.y, star.z)
                                val base = projection.project(star.x, star.y, star.mood.deckZ())
                                val hit = tapRadius * roof.scale.coerceIn(0.85f, 1.3f)
                                val distance = min(
                                    (roof.position - tap).getDistance(),
                                    distanceToSegment(tap, base.position, roof.position),
                                )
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
                                    val projected = projection.project(mood.districtX(), mood.districtY(), mood.deckZ())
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

            // which way the camera looks across the ground: a wall is drawn only when it faces the viewer
            val rollCos = cos(camera.roll)
            val rollSin = sin(camera.roll)
            val camX = -sin(camera.yaw) * rollCos - cos(camera.pitch) * cos(camera.yaw) * rollSin
            val camY = sin(camera.yaw) * rollSin - cos(camera.pitch) * cos(camera.yaw) * rollCos
            val camZ = sin(camera.pitch) * cos(camera.yaw)

            drawRect(
                brush = Brush.verticalGradient(
                    colors = listOf(Color(0xFF04030C), Color(0xFF090720), Color(0xFF050312)),
                    startY = 0f,
                    endY = height,
                ),
            )

            // slow aurora blobs behind the skyline
            val blobOne = Offset(
                width * (0.24f + 0.05f * sin(now * 0.17f)),
                height * (0.22f + 0.04f * cos(now * 0.21f)),
            )
            val blobTwo = Offset(
                width * (0.78f + 0.04f * cos(now * 0.14f)),
                height * (0.62f + 0.05f * sin(now * 0.19f)),
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(Color(0xFF4423A8).copy(alpha = 0.30f), Color.Transparent),
                    center = blobOne,
                    radius = width * 0.62f,
                ),
                radius = width * 0.62f,
                center = blobOne,
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(Color(0xFF8F1F63).copy(alpha = 0.20f), Color.Transparent),
                    center = blobTwo,
                    radius = width * 0.55f,
                ),
                radius = width * 0.55f,
                center = blobTwo,
            )

            for (star in dust) {
                val twinkle = 0.5f + 0.5f * sin(now * star.speed + star.phase)
                drawCircle(
                    color = Color.White.copy(alpha = 0.05f + 0.14f * twinkle),
                    radius = star.radius,
                    center = Offset(star.x * width, star.y * height),
                )
            }

            // the city's own light spilling onto the clouds underneath it
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(Color(0xFF2750FF).copy(alpha = 0.18f), Color.Transparent),
                    center = viewCenter + Offset(0f, radius * zoom * 0.42f),
                    radius = radius * zoom * 1.15f,
                ),
                radius = radius * zoom * 1.15f,
                center = viewCenter + Offset(0f, radius * zoom * 0.42f),
            )

            val artist = CityArtist(
                scope = this,
                projection = projection,
                camX = camX,
                camY = camY,
                camZ = camZ,
                dp = 1.dp.toPx(),
                scale = radius * zoom,
                zoom = zoom,
                now = now,
            )

            // swap the painter's order so towers in front always cover the ones behind them
            for (district in order.districts) {
                val focus = selectedMood == null || selectedMood == district.mood
                artist.district(district, selectedMood == district.mood, focus)
                artist.cars(district, if (focus) 1f else 0.12f)
                artist.bridges(bridges, district.mood, if (focus) 1f else 0.15f, selectedSongId, playingSongId)
                for (building in order.buildings[district.mood].orEmpty()) {
                    artist.building(
                        building = building,
                        selected = building.star.song.id == selectedSongId,
                        playing = building.star.song.id == playingSongId,
                        focus = focus,
                    )
                }
            }

            // district street signs, fading out once the listener is close enough to read the towers themselves
            val signAlpha = ((2.35f - zoom) / 0.6f).coerceIn(0f, 1f)
            if (signAlpha > 0.02f) {
                labelPaint.textSize = labelSize
                for (mood in VibeMood.entries) {
                    val point = projection.project(
                        mood.districtX(),
                        mood.districtY() - VibeDistrictHalf + 0.045f,
                        mood.deckZ() + 0.012f,
                    ).position
                    if (point.x < -40f || point.x > width + 40f || point.y < -40f || point.y > height + 40f) continue
                    labelPaint.color = mood.accent().copy(alpha = signAlpha * 0.62f).toArgb()
                    drawContext.canvas.nativeCanvas.drawText(labels[mood] ?: "", point.x, point.y, labelPaint)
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
                text = cityLegend.uppercase(),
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

/** Draws the floating districts, their towers and their traffic, one projection at a time. */
private class CityArtist(
    private val scope: DrawScope,
    private val projection: VibeProjection,
    private val camX: Float,
    private val camY: Float,
    private val camZ: Float,
    /** one dp in pixels */
    private val dp: Float,
    /** pixels per world unit at the centre of the view */
    private val scale: Float,
    private val zoom: Float,
    private val now: Float,
) {
    private fun at(x: Float, y: Float, z: Float): VibeProjected = projection.project(x, y, z)

    private fun facing(nx: Float, ny: Float): Boolean = nx * camX + ny * camY > 0.0001f

    private fun towerPath(a: VibeProjected, b: VibeProjected, c: VibeProjected, d: VibeProjected): Path =
        Path().apply {
            moveTo(a.position.x, a.position.y)
            lineTo(b.position.x, b.position.y)
            lineTo(c.position.x, c.position.y)
            lineTo(d.position.x, d.position.y)
            close()
        }

    fun district(district: VibeDistrict, selected: Boolean, focus: Boolean) {
        val h = district.half
        val z = district.z
        val accent = district.mood.accent()
        val x0 = district.centerX - h
        val x1 = district.centerX + h
        val y0 = district.centerY - h
        val y1 = district.centerY + h
        val slab = 0.035f
        val tie = if (focus) 1f else 0.22f
        val glow = if (selected) 1f else 0.55f

        // the platform's dark underside, so a tilted view shows a floating slab instead of a flat sheet
        if (camZ > 0f) {
            val bottom = towerPath(at(x0, y0, z - slab), at(x1, y0, z - slab), at(x1, y1, z - slab), at(x0, y1, z - slab))
            scope.drawPath(bottom, Color(0xFF06050F).copy(alpha = 0.9f * tie))
        }
        val east = listOf(at(x1, y0, z), at(x1, y1, z), at(x1, y1, z - slab), at(x1, y0, z - slab))
        val west = listOf(at(x0, y0, z), at(x0, y1, z), at(x0, y1, z - slab), at(x0, y0, z - slab))
        val south = listOf(at(x0, y1, z), at(x1, y1, z), at(x1, y1, z - slab), at(x0, y1, z - slab))
        val north = listOf(at(x0, y0, z), at(x1, y0, z), at(x1, y0, z - slab), at(x0, y0, z - slab))
        for ((normal, wall) in listOf(
            (1f to 0f) to east,
            (-1f to 0f) to west,
            (0f to 1f) to south,
            (0f to -1f) to north,
        )) {
            if (!facing(normal.first, normal.second)) continue
            val path = towerPath(wall[0], wall[1], wall[2], wall[3])
            scope.drawPath(path, accent.copy(alpha = 0.10f * tie * glow))
            val lipStart = wall[0].position
            val lipEnd = wall[1].position
            scope.drawLine(accent.copy(alpha = 0.38f * tie * glow), lipStart, lipEnd, dp * 1.1f, cap = StrokeCap.Round)
        }

        // the deck itself
        val plate = towerPath(at(x0, y0, z), at(x1, y0, z), at(x1, y1, z), at(x0, y1, z))
        val center = at(district.centerX, district.centerY, z)
        val glowRadius = (at(x1, y1, z).position - center.position).getDistance().coerceAtLeast(1f)
        scope.drawPath(
            plate,
            Brush.radialGradient(
                colors = listOf(
                    accent.copy(alpha = (if (selected) 0.20f else 0.09f) * tie),
                    Color(0xFF07061A).copy(alpha = 0.94f * tie),
                ),
                center = center.position,
                radius = glowRadius,
            ),
        )

        // street grid
        for (step in 1..3) {
            val f = step / 4f
            val across = y0 + (y1 - y0) * f
            scope.drawLine(
                accent.copy(alpha = 0.10f * tie),
                at(x0, across, z).position,
                at(x1, across, z).position,
                dp * 0.6f,
            )
            val along = x0 + (x1 - x0) * f
            scope.drawLine(
                accent.copy(alpha = 0.10f * tie),
                at(along, y0, z).position,
                at(along, y1, z).position,
                dp * 0.6f,
            )
        }

        // neon rim, brighter on the chosen district
        val pulse = 0.5f + 0.5f * sin(now * 1.6f)
        scope.drawPath(plate, accent.copy(alpha = 0.10f * tie), style = Stroke(dp * 4f))
        scope.drawPath(
            plate,
            accent.copy(alpha = (0.34f + 0.22f * pulse) * tie * glow),
            style = Stroke(dp * (if (selected) 1.6f else 1.1f)),
        )
    }

    fun cars(district: VibeDistrict, alpha: Float) {
        if (alpha <= 0.02f) return
        val z = district.z + 0.004f
        for (car in district.cars) {
            val speed = car.speed * if (car.clockwise) -1f else 1f
            val angle = (car.phase + now * speed) * 2f * PI.toFloat()
            val x = district.centerX + cos(angle) * car.radius
            val y = district.centerY - sin(angle) * car.radius * 0.72f
            val tail = angle - 0.20f * if (car.clockwise) -1f else 1f
            val x2 = district.centerX + cos(tail) * car.radius
            val y2 = district.centerY - sin(tail) * car.radius * 0.72f
            val head = at(x, y, z).position
            val behind = at(x2, y2, z).position
            val width = (car.size * scale * 0.85f).coerceIn(dp * 1.1f, dp * 3.4f)
            scope.drawLine(car.color.copy(alpha = 0.22f * alpha), behind, head, width * 3.4f, cap = StrokeCap.Round)
            scope.drawLine(car.color.copy(alpha = 0.85f * alpha), behind, head, width, cap = StrokeCap.Round)
            scope.drawCircle(Color.White.copy(alpha = 0.75f * alpha), width * 0.55f, head)
        }
    }

    fun bridges(
        edges: List<Pair<VibeStar, VibeStar>>,
        mood: VibeMood,
        alpha: Float,
        selectedSongId: String?,
        playingSongId: String?,
    ) {
        if (alpha <= 0.02f) return
        for ((a, b) in edges) {
            if (a.mood != mood || b.mood != mood) continue
            val lit = selectedSongId != null && (a.song.id == selectedSongId || b.song.id == selectedSongId) ||
                playingSongId != null && (a.song.id == playingSongId || b.song.id == playingSongId)
            val start = at(a.x, a.y, a.z).position
            val end = at(b.x, b.y, b.z).position
            if (start.x < -60f || start.x > scope.size.width + 60f || start.y < -60f || start.y > scope.size.height + 60f) continue
            if (end.x < -60f || end.x > scope.size.width + 60f || end.y < -60f || end.y > scope.size.height + 60f) continue
            val color = lerp(a.color, b.color, 0.5f)
            scope.drawLine(
                color.copy(alpha = (if (lit) 0.42f else 0.09f) * alpha),
                start,
                end,
                dp * (if (lit) 1.2f else 0.7f),
                cap = StrokeCap.Round,
            )
        }
    }

    fun building(building: VibeBuilding, selected: Boolean, playing: Boolean, focus: Boolean) {
        val star = building.star
        val roofPoint = at(building.baseX, building.baseY, building.topZ)
        // a tower far outside the view is skipped before any of its faces are built
        if (roofPoint.position.x < -80f || roofPoint.position.x > scope.size.width + 80f ||
            roofPoint.position.y < -80f || roofPoint.position.y > scope.size.height + 80f
        ) return

        val w = building.width
        val x = building.baseX
        val y = building.baseY
        val baseZ = building.baseZ
        val topZ = building.topZ
        val tie = if (focus) 1f else 0.10f
        val color = star.color
        val seedPhase = (building.seed and 0xFF) / 255f * 2f * PI.toFloat()
        val flicker = 0.80f + 0.20f * sin(now * 1.35f + seedPhase)
        val dark = lerp(Color(0xFF07061A), color, 0.18f)
        val lit = lerp(Color(0xFF0E0C2C), color, 0.55f)
        val heightPx = at(x, y, baseZ).position.y - roofPoint.position.y
        // from across the map a tower is a few pixels tall: a body and a light, no lit floors and no outlines
        val detailed = heightPx > dp * 16f

        if (detailed) {
            val topLeftBack = at(x - w, y - w, topZ)
            val topRightBack = at(x + w, y - w, topZ)
            val topRightFront = at(x + w, y + w, topZ)
            val topLeftFront = at(x - w, y + w, topZ)

            fun wall(a: VibeProjected, b: VibeProjected, bottomA: VibeProjected, bottomB: VibeProjected) {
                val path = towerPath(bottomA, bottomB, b, a)
                val topY = min(a.position.y, b.position.y)
                val bottomY = max(bottomA.position.y, bottomB.position.y)
                scope.drawPath(
                    path,
                    Brush.verticalGradient(
                        colors = listOf(lit.copy(alpha = 0.66f * tie), dark.copy(alpha = 0.88f * tie)),
                        startY = topY,
                        endY = bottomY.coerceAtLeast(topY + 1f),
                    ),
                )
                scope.drawPath(path, color.copy(alpha = 0.34f * tie), style = Stroke(dp * 0.8f))
                // lit floors: a thin horizontal strip or two, enough to read as windows from across the map
                for (v in floatArrayOf(0.34f, 0.68f)) {
                    scope.drawLine(
                        color.copy(alpha = 0.30f * tie * flicker),
                        mixOffset(bottomA.position, a.position, v),
                        mixOffset(bottomB.position, b.position, v),
                        dp * 0.85f,
                        cap = StrokeCap.Round,
                    )
                }
            }

            if (facing(1f, 0f)) {
                wall(topRightBack, topRightFront, at(x + w, y - w, baseZ), at(x + w, y + w, baseZ))
            }
            if (facing(-1f, 0f)) {
                wall(topLeftFront, topLeftBack, at(x - w, y + w, baseZ), at(x - w, y - w, baseZ))
            }
            if (facing(0f, 1f)) {
                wall(topRightFront, topLeftFront, at(x + w, y + w, baseZ), at(x - w, y + w, baseZ))
            }
            if (facing(0f, -1f)) {
                wall(topLeftBack, topRightBack, at(x - w, y - w, baseZ), at(x + w, y - w, baseZ))
            }

            if (camZ > 0f) {
                val roof = towerPath(topLeftBack, topRightBack, topRightFront, topLeftFront)
                scope.drawPath(roof, lerp(dark, color, 0.32f).copy(alpha = 0.96f * tie))
                scope.drawPath(roof, color.copy(alpha = 0.55f * tie), style = Stroke(dp * 0.7f))
            }
        }

        // the song's own light on the roof
        val depthScale = roofPoint.scale.coerceIn(0.82f, 1.32f)
        val baseRadius = star.radius * dp * (0.9f + 0.16f * (zoom - 1f).coerceIn(0f, 1.4f)) * depthScale
        val phase = (star.song.id.hashCode() and 0xFF) / 255f * (2f * PI.toFloat())
        val pulse = 0.86f + 0.14f * sin(now * 1.15f + phase)

        if (playing) {
            val live = 0.5f + 0.5f * sin(now * 2.6f + phase)
            scope.drawCircle(
                Color(0xFF8FE9FF).copy(alpha = 0.18f * tie * (0.55f + 0.45f * live)),
                baseRadius * (5.2f + live * 1.6f),
                roofPoint.position,
            )
            scope.drawCircle(
                Color.White.copy(alpha = 0.82f * tie),
                baseRadius * (2.8f + live * 0.8f),
                roofPoint.position,
                style = Stroke(dp * 1.3f),
            )
        }
        if (selected) {
            scope.drawCircle(color.copy(alpha = 0.16f * pulse), baseRadius * 5.2f, roofPoint.position)
        }
        scope.drawCircle(color.copy(alpha = 0.10f * tie * pulse), baseRadius * 3.4f, roofPoint.position)
        scope.drawCircle(color.copy(alpha = 0.24f * tie * pulse), baseRadius * 1.9f, roofPoint.position)
        scope.drawCircle(color.copy(alpha = 0.94f * tie), baseRadius, roofPoint.position)
        scope.drawCircle(Color.White.copy(alpha = 0.62f * tie), baseRadius * 0.34f, roofPoint.position)
        if (star.liked) {
            scope.drawCircle(
                Color.White.copy(alpha = 0.52f * tie),
                baseRadius * 0.52f,
                roofPoint.position,
                style = Stroke(dp * 0.8f),
            )
        }
        if (selected) {
            val ring = baseRadius * 2.7f + (1.2f + 1.6f * pulse)
            scope.drawCircle(
                Color.White.copy(alpha = 0.82f),
                ring,
                roofPoint.position,
                style = Stroke(dp * 1.3f),
            )
        }
    }
}

private fun mixOffset(start: Offset, end: Offset, fraction: Float): Offset =
    Offset(start.x + (end.x - start.x) * fraction, start.y + (end.y - start.y) * fraction)

private fun distanceToSegment(point: Offset, start: Offset, end: Offset): Float {
    val dx = end.x - start.x
    val dy = end.y - start.y
    val lengthSquared = dx * dx + dy * dy
    if (lengthSquared <= 0.0001f) return (point - start).getDistance()
    val t = (((point.x - start.x) * dx + (point.y - start.y) * dy) / lengthSquared).coerceIn(0f, 1f)
    return (point - Offset(start.x + dx * t, start.y + dy * t)).getDistance()
}

private class DustStar(
    val x: Float,
    val y: Float,
    val radius: Float,
    val phase: Float,
    val speed: Float,
)
