// the floating card that appears when the map is zoomed in: song info first, then lyrics for the song that is playing

package com.mochyy.mochymusic.ui.screens.vibe

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.mochyy.mochymusic.LocalPlayerConnection
import com.mochyy.mochymusic.R
import com.mochyy.mochymusic.db.entities.LyricsEntity
import com.mochyy.mochymusic.db.entities.Song
import com.mochyy.mochymusic.extensions.toMediaItem
import com.mochyy.mochymusic.lyrics.LyricsEntry
import com.mochyy.mochymusic.lyrics.LyricsUtils
import com.mochyy.mochymusic.ui.theme.InterFontFamily
import com.mochyy.mochymusic.ui.utils.resize
import kotlinx.coroutines.flow.collect
import kotlin.math.min

private enum class ZoomOverlayMode { NONE, INFO, LYRICS }

private data class ZoomOverlayTarget(val mode: ZoomOverlayMode, val songId: String)

private data class ParsedVibeLyrics(val lines: List<LyricsEntry>, val unsynced: Boolean)

@Composable
fun VibeZoomOverlay(
    stars: List<VibeStar>,
    selectedSongId: String?,
    camera: VibeCameraState,
    modifier: Modifier = Modifier,
) {
    val connection = LocalPlayerConnection.current
    val currentSong by produceState<Song?>(initialValue = null, connection) {
        connection?.currentSong?.collect { value = it }
    }
    val playingId = currentSong?.id
    val lyricsEntity by produceState<LyricsEntity?>(initialValue = null, connection) {
        connection?.currentLyrics?.collect { value = it }
    }
    // a row from the previous song can linger for a frame while the player switches, so only trust one that matches
    val activeLyrics = lyricsEntity?.takeIf { it.id == playingId }
    val zoom = camera.zoom
    val focused by remember(stars, selectedSongId) {
        derivedStateOf { focusedStar(stars, selectedSongId, camera) }
    }
    val star = focused
    val mode = when {
        zoom >= VibeLyricsZoom && star != null && star.song.id == playingId -> ZoomOverlayMode.LYRICS
        zoom >= VibeInfoZoom && star != null -> ZoomOverlayMode.INFO
        else -> ZoomOverlayMode.NONE
    }
    val target = if (mode == ZoomOverlayMode.NONE || star == null) null else ZoomOverlayTarget(mode, star.song.id)

    var fetchedRaw by remember(star?.song?.id) { mutableStateOf<String?>(null) }
    var fetchDone by remember(star?.song?.id) { mutableStateOf(false) }

    LaunchedEffect(mode, star?.song?.id, activeLyrics?.lyrics) {
        if (mode != ZoomOverlayMode.LYRICS) return@LaunchedEffect
        val active = star ?: return@LaunchedEffect
        if (fetchDone) return@LaunchedEffect
        val existing = activeLyrics?.lyrics
        if (existing == LyricsEntity.LYRICS_NOT_FOUND) {
            fetchDone = true
            return@LaunchedEffect
        }
        if (!existing.isNullOrBlank()) {
            fetchDone = true
            return@LaunchedEffect
        }
        val item = runCatching { active.song.toMediaItem() }.getOrNull()
        if (item == null) {
            fetchDone = true
            return@LaunchedEffect
        }
        val fetched = runCatching { connection?.fetchLyricsForMixIt(item) }.getOrNull()
        if (!fetched.isNullOrBlank() && fetched != LyricsEntity.LYRICS_NOT_FOUND) fetchedRaw = fetched
        fetchDone = true
    }

    val rawFromDb = activeLyrics?.lyrics?.takeIf { it.isNotBlank() && it != LyricsEntity.LYRICS_NOT_FOUND }
    val rawLyrics = rawFromDb ?: fetchedRaw
    val parsed = remember(rawLyrics) { parseLyrics(rawLyrics) }

    val position by produceState(initialValue = 0L, connection, mode) {
        if (mode == ZoomOverlayMode.LYRICS) {
            connection?.progressState?.collect { value = it.position }
        }
    }
    val offset by produceState(initialValue = 0, connection, mode) {
        if (mode == ZoomOverlayMode.LYRICS) {
            connection?.lyricsOffsetMs?.collect { value = it }
        }
    }
    val currentLine = if (parsed == null || parsed.unsynced) {
        -1
    } else {
        val index = LyricsUtils.findCurrentLineIndex(parsed.lines, position + offset)
        index.coerceIn(0, parsed.lines.lastIndex.coerceAtLeast(0))
    }

    AnimatedContent(
        targetState = target,
        contentKey = { state -> state?.let { "${it.mode}:${it.songId}" } },
        transitionSpec = {
            (
                fadeIn(tween(260)) +
                    scaleIn(initialScale = 0.9f, animationSpec = spring(dampingRatio = 0.78f, stiffness = 320f)) +
                    slideInVertically(tween(280)) { -it / 5 }
            ) togetherWith (
                fadeOut(tween(160)) +
                    scaleOut(targetScale = 0.94f, animationSpec = tween(160))
            )
        },
        label = "vibe-zoom-overlay",
        modifier = modifier,
    ) { state ->
        val activeStar = state?.let { target -> stars.firstOrNull { it.song.id == target.songId } }
        if (state == null || activeStar == null) {
            Box(Modifier)
        } else {
            when (state.mode) {
                ZoomOverlayMode.INFO -> ZoomInfoCard(
                    star = activeStar,
                    isPlaying = activeStar.song.id == playingId,
                    zoom = zoom,
                )
                ZoomOverlayMode.LYRICS -> ZoomLyricsCard(
                    star = activeStar,
                    parsed = parsed,
                    currentLine = currentLine,
                    loading = rawLyrics == null && !fetchDone,
                )
                ZoomOverlayMode.NONE -> Box(Modifier)
            }
        }
    }
}

private fun focusedStar(
    stars: List<VibeStar>,
    selectedSongId: String?,
    camera: VibeCameraState,
): VibeStar? {
    if (stars.isEmpty()) return null
    if (camera.zoom < VibeInfoZoom - 0.25f) return null
    if (selectedSongId != null) {
        stars.firstOrNull { it.song.id == selectedSongId }?.let { return it }
    }
    val bounds = camera.bounds
    if (bounds.width <= 0f || bounds.height <= 0f) return null
    val projection = camera.projection()
    val center = Offset(bounds.width / 2f, bounds.height / 2f)
    var best: VibeStar? = null
    var bestDistance = Float.MAX_VALUE
    for (star in stars) {
        val projected = projection.project(star.x, star.y, star.z).position
        val distance = (projected - center).getDistance()
        if (distance < bestDistance) {
            bestDistance = distance
            best = star
        }
    }
    val limit = min(bounds.width, bounds.height) * 0.34f
    return if (best != null && bestDistance <= limit) best else null
}

private fun parseLyrics(raw: String?): ParsedVibeLyrics? {
    if (raw.isNullOrBlank()) return null
    return runCatching {
        val timed = LyricsUtils.parseLyricsCached(raw)
        when {
            timed.isEmpty() -> ParsedVibeLyrics(LyricsUtils.parsePlainLyrics(raw), unsynced = true)
            LyricsUtils.isUnsynced(timed) -> ParsedVibeLyrics(timed, unsynced = true)
            else -> ParsedVibeLyrics(timed, unsynced = false)
        }
    }.getOrNull()
}

@Composable
private fun ZoomInfoCard(star: VibeStar, isPlaying: Boolean, zoom: Float) {
    val shape = RoundedCornerShape(20.dp)
    val accent = star.mood.accent()
    val pulse by rememberInfiniteTransition(label = "vibe-info-pulse").animateFloat(
        initialValue = 0.45f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
        label = "vibe-info-pulse-value",
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 10.dp)
            .clip(shape)
            .background(
                Brush.verticalGradient(
                    listOf(Color(0xFF15112F).copy(alpha = 0.94f), Color(0xFF0A081A).copy(alpha = 0.94f)),
                ),
            )
            .border(
                width = 1.dp,
                brush = Brush.horizontalGradient(
                    listOf(accent.copy(alpha = 0.62f), Color(0xFF8FE9FF).copy(alpha = 0.22f), Color.Transparent),
                ),
                shape = shape,
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AsyncImage(
            model = star.song.song.thumbnailUrl?.resize(160, 160),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.size(48.dp).clip(RoundedCornerShape(12.dp)),
        )
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = star.song.song.title,
                    color = Color(0xFFF3F1FF),
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (isPlaying) {
                    Spacer(Modifier.width(6.dp))
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(Color(0xFF8FE9FF).copy(alpha = pulse)),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = stringResource(R.string.vibemap_now_playing),
                        color = Color(0xFF8FE9FF),
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.Bold,
                        fontSize = 8.5.sp,
                        letterSpacing = 0.8.sp,
                    )
                }
            }
            Text(
                text = star.song.artists.joinToString { it.name }.ifBlank { star.song.song.albumName.orEmpty() },
                color = Color(0xFFA79EC4),
                fontFamily = InterFontFamily,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(accent))
                Spacer(Modifier.width(5.dp))
                Text(
                    text = stringResource(star.mood.labelRes),
                    color = accent,
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 10.sp,
                )
                star.point.bpm?.let { bpm ->
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.vibemap_bpm, bpm),
                        color = Color(0xFFA79EC4),
                        fontFamily = InterFontFamily,
                        fontSize = 10.sp,
                    )
                }
                star.point.key?.let { key ->
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = key.replace("major", "maj").replace("minor", "min"),
                        color = Color(0xFFA79EC4),
                        fontFamily = InterFontFamily,
                        fontSize = 10.sp,
                    )
                }
            }
            if (isPlaying) {
                Spacer(Modifier.height(5.dp))
                val progress = ((zoom - VibeInfoZoom) / (VibeLyricsZoom - VibeInfoZoom)).coerceIn(0f, 1f)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(2.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.10f)),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(progress.coerceAtLeast(0.02f))
                                .height(2.dp)
                                .clip(CircleShape)
                                .background(Brush.horizontalGradient(listOf(Color(0xFF8FE9FF), accent))),
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.vibemap_zoom_lyrics_hint),
                        color = Color(0xFFBFEFFF).copy(alpha = 0.72f + 0.25f * pulse),
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.Medium,
                        fontSize = 9.sp,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun ZoomLyricsCard(
    star: VibeStar,
    parsed: ParsedVibeLyrics?,
    currentLine: Int,
    loading: Boolean,
) {
    val shape = RoundedCornerShape(22.dp)
    val accent = star.mood.accent()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 10.dp)
            .clip(shape)
            .background(
                Brush.verticalGradient(
                    listOf(Color(0xFF161030).copy(alpha = 0.95f), Color(0xFF0A0719).copy(alpha = 0.95f)),
                ),
            )
            .border(
                width = 1.dp,
                brush = Brush.horizontalGradient(
                    listOf(accent.copy(alpha = 0.7f), Color(0xFF8FE9FF).copy(alpha = 0.26f), Color.Transparent),
                ),
                shape = shape,
            )
            .padding(horizontal = 14.dp, vertical = 11.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            AsyncImage(
                model = star.song.song.thumbnailUrl?.resize(120, 120),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(32.dp).clip(RoundedCornerShape(9.dp)),
            )
            Spacer(Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = star.song.song.title,
                    color = Color(0xFFF3F1FF),
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.Bold,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = star.song.artists.joinToString { it.name }.ifBlank { star.song.song.albumName.orEmpty() },
                    color = Color(0xFFA79EC4),
                    fontFamily = InterFontFamily,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(Color(0xFF8FE9FF).copy(alpha = 0.12f))
                    .border(1.dp, Color(0xFF8FE9FF).copy(alpha = 0.35f), CircleShape)
                    .padding(horizontal = 7.dp, vertical = 3.dp),
            ) {
                Text(
                    text = stringResource(R.string.vibemap_now_playing),
                    color = Color(0xFFBFEFFF),
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.Bold,
                    fontSize = 8.sp,
                    letterSpacing = 0.8.sp,
                )
            }
        }
        Spacer(Modifier.height(9.dp))
        when {
            parsed != null && parsed.lines.isNotEmpty() && parsed.unsynced -> {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    parsed.lines.take(3).forEachIndexed { index, line ->
                        if (index > 0) Spacer(Modifier.height(3.dp))
                        Text(
                            text = line.text,
                            color = Color.White.copy(alpha = if (index == 0) 0.95f else 0.55f),
                            fontFamily = InterFontFamily,
                            fontWeight = if (index == 0) FontWeight.SemiBold else FontWeight.Normal,
                            fontSize = if (index == 0) 14.sp else 11.5.sp,
                            textAlign = TextAlign.Center,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            parsed != null && parsed.lines.isNotEmpty() -> {
                val lines = parsed.lines
                val displayed = currentLine.coerceIn(0, lines.lastIndex)
                AnimatedContent(
                    targetState = displayed,
                    transitionSpec = {
                        (
                            slideInVertically(tween(260)) { it / 2 } + fadeIn(tween(220))
                        ) togetherWith (
                            slideOutVertically(tween(220)) { -it / 2 } + fadeOut(tween(170))
                        )
                    },
                    label = "vibe-lyric-line",
                ) { index ->
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = lines.getOrNull(index - 1)?.text.orEmpty(),
                            color = Color.White.copy(alpha = 0.34f),
                            fontFamily = InterFontFamily,
                            fontSize = 11.5.sp,
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = lines.getOrNull(index)?.text.orEmpty(),
                            color = Color.White,
                            fontFamily = InterFontFamily,
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.5.sp,
                            lineHeight = 20.sp,
                            textAlign = TextAlign.Center,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = lines.getOrNull(index + 1)?.text.orEmpty(),
                            color = Color.White.copy(alpha = 0.42f),
                            fontFamily = InterFontFamily,
                            fontSize = 11.5.sp,
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
            loading -> {
                val transition = rememberInfiniteTransition(label = "vibe-lyrics-loading")
                val alpha by transition.animateFloat(
                    initialValue = 0.35f,
                    targetValue = 0.9f,
                    animationSpec = infiniteRepeatable(tween(800), RepeatMode.Reverse),
                    label = "vibe-lyrics-loading-alpha",
                )
                Text(
                    text = stringResource(R.string.vibemap_lyrics_loading),
                    color = accent.copy(alpha = alpha),
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.Medium,
                    fontSize = 12.5.sp,
                )
            }
            else -> {
                Text(
                    text = stringResource(R.string.vibemap_lyrics_missing),
                    color = Color(0xFFA79EC4),
                    fontFamily = InterFontFamily,
                    fontSize = 12.sp,
                )
            }
        }
    }
}
