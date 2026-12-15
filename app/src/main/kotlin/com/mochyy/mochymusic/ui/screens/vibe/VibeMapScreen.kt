// the vibe map screen: reads the library, scans what is missing, and turns the analysis into a sky you can play

package com.mochyy.mochymusic.ui.screens.vibe

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import coil3.compose.AsyncImage
import com.mochyy.mochymusic.LocalDatabase
import com.mochyy.mochymusic.LocalPlayerAwareWindowInsets
import com.mochyy.mochymusic.LocalPlayerConnection
import com.mochyy.mochymusic.R
import com.mochyy.mochymusic.db.entities.Song
import com.mochyy.mochymusic.extensions.toMediaItem
import com.mochyy.mochymusic.playback.queues.ListQueue
import com.mochyy.mochymusic.ui.theme.InterFontFamily
import com.mochyy.mochymusic.ui.utils.resize
import com.mochyy.mochymusic.ui.utils.stableSystemBars
import com.mochyy.mochymusic.vibe.VibePoint
import com.mochyy.mochymusic.vibe.VibeScanProgress
import kotlinx.coroutines.flow.collect
import kotlin.math.min
import kotlin.random.Random

private const val ScanBatch = 40
private const val AutoScanBatch = 8
private val Ink = Color(0xFFF3F1FF)
private val MutedInk = Color(0xFF9B96BC)

@Composable
fun VibeMapScreen(navController: NavController) {
    val database = LocalDatabase.current
    val connection = LocalPlayerConnection.current
    val context = androidx.compose.ui.platform.LocalContext.current
    val songs by database.songsByRowIdAsc().collectAsState(initial = emptyList())
    val scope = rememberCoroutineScope()
    val camera = remember { VibeCameraState() }

    var vibes by remember { mutableStateOf<Map<String, VibePoint>>(emptyMap()) }
    var cacheLoaded by remember { mutableStateOf(false) }
    var autoScanStarted by remember { mutableStateOf(false) }
    val progress by produceState<VibeScanProgress?>(initialValue = null, connection) {
        connection?.vibeScan?.collect { value = it }
    }
    val currentSong by produceState<Song?>(initialValue = null, connection) {
        connection?.currentSong?.collect { value = it }
    }
    val playingSongId = currentSong?.id
    val scanning = progress?.active == true
    var selectedMood by remember { mutableStateOf<VibeMood?>(null) }
    var selectedSongId by remember { mutableStateOf<String?>(null) }
    val attempted = remember { mutableSetOf<String>() }

    val stars = remember(songs, vibes) { normalizeVibeStars(songs, vibes) }
    val counts = remember(stars) {
        VibeMood.entries.associateWith { mood -> stars.count { it.mood == mood } }
    }
    val remaining = remember(songs, vibes) { songs.count { it.id !in vibes } }

    fun startScan(targets: List<Song>) {
        val player = connection ?: return
        if (targets.isEmpty()) return
        player.startVibeScan(targets.map { it.toMediaItem() })
    }

    fun scanNextBatch() {
        val targets = songs
            .filter { it.id !in vibes }
            .sortedByDescending { it.song.totalPlayTime }
            .take(ScanBatch)
        startScan(targets)
    }

    LaunchedEffect(songs, connection) {
        val player = connection ?: return@LaunchedEffect
        if (songs.isEmpty()) {
            cacheLoaded = true
            return@LaunchedEffect
        }
        val cached = runCatching { player.cachedVibes(songs.map { it.id }) }.getOrDefault(emptyMap())
        if (cached.isNotEmpty()) vibes = vibes + cached
        cacheLoaded = true
        if (!autoScanStarted && cached.size < AutoScanBatch) {
            autoScanStarted = true
            val first = songs
                .sortedByDescending { it.song.totalPlayTime }
                .filter { it.id !in cached && attempted.add(it.id) }
                .take(AutoScanBatch)
            if (first.isNotEmpty()) startScan(first)
        }
    }

    // the service owns the scan; draw stars as its points arrive, even after leaving and reopening this screen
    LaunchedEffect(progress?.results) {
        val results = progress?.results
        if (!results.isNullOrEmpty()) vibes = vibes + results
    }

    fun playRegion(mood: VibeMood, first: VibeStar? = null) {
        val player = connection ?: return
        val center = Offset(mood.districtX(), mood.districtY())
        val region = stars
            .filter { it.mood == mood && it.song.id != first?.song?.id }
            .sortedBy { star ->
                val dx = star.x - center.x
                val dy = star.y - center.y
                dx * dx + dy * dy + Random.nextFloat() * 0.10f
            }
        val queue = buildList {
            first?.let { add(it) }
            addAll(region)
        }
        if (queue.isEmpty()) return
        player.playQueue(
            ListQueue(
                title = context.getString(mood.labelRes),
                items = queue.map { it.song.toMediaItem() },
            ),
        )
    }

    Box(modifier = Modifier.fillMaxSize().background(Color(0xFF05030E))) {
        Column(modifier = Modifier.fillMaxSize()) {
            val topInset = WindowInsets.stableSystemBars.asPaddingValues().calculateTopPadding()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = topInset + 6.dp, start = 10.dp, end = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(42.dp)
                        .clip(CircleShape)
                        .clickable { navController.navigateUp() },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.arrow_back),
                        contentDescription = null,
                        tint = Ink.copy(alpha = 0.86f),
                        modifier = Modifier.size(21.dp),
                    )
                }
                Column(modifier = Modifier.weight(1f).padding(start = 4.dp)) {
                    Text(
                        text = stringResource(R.string.vibemap_title),
                        color = Ink,
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.Bold,
                        fontSize = 24.sp,
                        letterSpacing = (-0.4).sp,
                    )
                    Text(
                        text = if (stars.isEmpty()) {
                            stringResource(R.string.vibemap_subtitle)
                        } else {
                            stringResource(R.string.vibemap_scanned, stars.size)
                        },
                        color = MutedInk,
                        fontFamily = InterFontFamily,
                        fontSize = 11.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (!scanning && remaining > 0) {
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.06f))
                            .clickable { scanNextBatch() }
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                painter = painterResource(R.drawable.sparks),
                                contentDescription = null,
                                tint = Color(0xFF8FE9FF),
                                modifier = Modifier.size(15.dp),
                            )
                            Spacer(Modifier.width(5.dp))
                            Text(
                                text = stringResource(R.string.vibemap_scan_more, min(remaining, ScanBatch)),
                                color = Color(0xFFBFEFFF),
                                fontFamily = InterFontFamily,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 11.sp,
                            )
                        }
                    }
                }
            }

            MoodChipsRow(
                selected = selectedMood,
                counts = counts,
                onSelect = { mood ->
                    selectedSongId = null
                    when {
                        mood == null || mood == selectedMood -> {
                            selectedMood = null
                            camera.reset(scope)
                        }
                        else -> {
                            selectedMood = mood
                            camera.flyToMood(scope, mood)
                        }
                    }
                },
                modifier = Modifier.padding(top = 8.dp),
            )

            if (scanning) {
                ScanProgress(
                    done = progress?.done ?: 0,
                    total = progress?.total ?: 0,
                    onStop = { connection?.cancelVibeScan() },
                )
            } else {
                Spacer(Modifier.height(6.dp))
            }

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                VibeMapCanvas(
                    stars = stars,
                    selectedMood = selectedMood,
                    selectedSongId = selectedSongId,
                    playingSongId = playingSongId,
                    camera = camera,
                    onSelect = { star ->
                        selectedSongId = star?.song?.id
                    },
                    onSelectMood = { mood ->
                        selectedSongId = null
                        if (selectedMood == mood) {
                            selectedMood = null
                            camera.reset(scope)
                        } else {
                            selectedMood = mood
                            camera.flyToMood(scope, mood)
                        }
                    },
                    onReset = {
                        selectedSongId = null
                        selectedMood = null
                        camera.reset(scope)
                    },
                )

                VibeZoomOverlay(
                    stars = stars,
                    selectedSongId = selectedSongId,
                    camera = camera,
                    modifier = Modifier.align(Alignment.TopCenter),
                )

                if (stars.isEmpty() && cacheLoaded) {
                    EmptyMap(
                        hasSongs = songs.isNotEmpty(),
                        scanning = scanning,
                        onScan = { scanNextBatch() },
                        modifier = Modifier.align(Alignment.Center),
                    )
                }
            }

            val panel: VibePanel = when {
                selectedSongId != null -> stars.firstOrNull { it.song.id == selectedSongId }?.let { VibePanel.Song(it) }
                    ?: VibePanel.Hint
                selectedMood != null -> VibePanel.Mood(selectedMood!!, counts[selectedMood] ?: 0)
                else -> VibePanel.Hint
            }
            Crossfade(
                targetState = panel,
                animationSpec = tween(240),
                label = "vibe-panel",
            ) { current ->
                when (current) {
                    is VibePanel.Song -> SongPanel(
                        star = current.star,
                        onPlay = { playRegion(current.star.mood, current.star) },
                    )
                    is VibePanel.Mood -> MoodPanel(
                        mood = current.mood,
                        count = current.count,
                        covers = stars.filter { it.mood == current.mood }.map { it.song.song.thumbnailUrl }.take(3),
                        onPlay = { playRegion(current.mood) },
                    )
                    VibePanel.Hint -> HintPanel()
                }
            }
        }
    }
}

private sealed interface VibePanel {
    data class Song(val star: VibeStar) : VibePanel
    data class Mood(val mood: VibeMood, val count: Int) : VibePanel
    data object Hint : VibePanel
}

@Composable
private fun MoodChipsRow(
    selected: VibeMood?,
    counts: Map<VibeMood, Int>,
    onSelect: (VibeMood?) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        MoodChip(
            label = stringResource(R.string.vibemap_all),
            count = counts.values.sum(),
            selected = selected == null,
            accent = Color(0xFF8FE9FF),
            onClick = { onSelect(null) },
        )
        VibeMood.entries.forEach { mood ->
            MoodChip(
                label = stringResource(mood.labelRes),
                count = counts[mood] ?: 0,
                selected = selected == mood,
                accent = mood.accent(),
                onClick = { onSelect(mood) },
            )
        }
    }
}

@Composable
private fun MoodChip(
    label: String,
    count: Int,
    selected: Boolean,
    accent: Color,
    onClick: () -> Unit,
) {
    val background by animateColorAsState(
        targetValue = if (selected) accent.copy(alpha = 0.18f) else Color.White.copy(alpha = 0.05f),
        animationSpec = tween(220),
        label = "chip-bg",
    )
    val border by animateColorAsState(
        targetValue = if (selected) accent.copy(alpha = 0.72f) else Color.White.copy(alpha = 0.08f),
        animationSpec = tween(220),
        label = "chip-border",
    )
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(background)
            .border(1.dp, border, CircleShape)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(if (selected) accent else accent.copy(alpha = 0.55f)))
        Spacer(Modifier.width(6.dp))
        Text(
            text = label,
            color = if (selected) Ink else Ink.copy(alpha = 0.72f),
            fontFamily = InterFontFamily,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            fontSize = 12.sp,
        )
        if (count > 0) {
            Spacer(Modifier.width(5.dp))
            Text(
                text = count.toString(),
                color = if (selected) accent else MutedInk,
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.Medium,
                fontSize = 10.sp,
            )
        }
    }
}

@Composable
private fun ScanProgress(done: Int, total: Int, onStop: () -> Unit) {
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(R.string.vibemap_scanning, (done + 1).coerceAtMost(total.coerceAtLeast(1)), total),
                color = MutedInk,
                fontFamily = InterFontFamily,
                fontSize = 11.sp,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = stringResource(R.string.vibemap_stop),
                color = Color(0xFF8FE9FF),
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = 11.sp,
                modifier = Modifier
                    .clip(CircleShape)
                    .clickable(onClick = onStop)
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            )
        }
        Spacer(Modifier.height(4.dp))
        LinearProgressIndicator(
            progress = { if (total > 0) done.toFloat() / total else 0f },
            modifier = Modifier.fillMaxWidth().height(3.dp).clip(CircleShape),
            color = Color(0xFF8FE9FF),
            trackColor = Color.White.copy(alpha = 0.08f),
        )
    }
}

@Composable
private fun EmptyMap(
    hasSongs: Boolean,
    scanning: Boolean,
    onScan: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(horizontal = 36.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Canvas(modifier = Modifier.size(108.dp)) {
            val center = Offset(size.width / 2f, size.height / 2f)
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(Color(0xFF7B5CFF).copy(alpha = 0.5f), Color.Transparent),
                    center = center,
                    radius = size.minDimension / 2f,
                ),
                radius = size.minDimension / 2f,
                center = center,
            )
            for (ring in 1..3) {
                drawCircle(
                    color = Color.White.copy(alpha = 0.08f),
                    radius = size.minDimension * ring / 8f,
                    center = center,
                    style = androidx.compose.ui.graphics.drawscope.Stroke(1.dp.toPx()),
                )
            }
            drawCircle(Color(0xFFB9A6FF), radius = 3.5.dp.toPx(), center = center)
            drawCircle(Color.White.copy(alpha = 0.8f), radius = 1.4.dp.toPx(), center = center)
        }
        Spacer(Modifier.height(16.dp))
        Text(
            text = if (hasSongs) stringResource(R.string.vibemap_empty_title) else stringResource(R.string.myradio_empty),
            color = Ink,
            fontFamily = InterFontFamily,
            fontWeight = FontWeight.Bold,
            fontSize = 18.sp,
        )
        if (hasSongs) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = stringResource(R.string.vibemap_empty_body),
                color = MutedInk,
                fontFamily = InterFontFamily,
                fontSize = 12.5.sp,
                lineHeight = 18.sp,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
            Spacer(Modifier.height(18.dp))
            GradientButton(
                text = stringResource(R.string.vibemap_scan_more, ScanBatch),
                accent = Color(0xFF8FE9FF),
                enabled = !scanning,
                onClick = onScan,
            )
        }
    }
}

@Composable
private fun SongPanel(star: VibeStar, onPlay: () -> Unit) {
    PanelShell {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AsyncImage(
                model = star.song.song.thumbnailUrl?.resize(240, 240),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(58.dp).clip(RoundedCornerShape(14.dp)),
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = star.song.song.title,
                    color = Ink,
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = star.song.artists.joinToString { it.name }.ifBlank { star.song.song.albumName.orEmpty() },
                    color = MutedInk,
                    fontFamily = InterFontFamily,
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(5.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(star.mood.accent()))
                    Spacer(Modifier.width(5.dp))
                    Text(
                        text = stringResource(star.mood.labelRes),
                        color = star.mood.accent(),
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 10.5.sp,
                    )
                    star.point.bpm?.let { bpm ->
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.vibemap_bpm, bpm),
                            color = MutedInk,
                            fontFamily = InterFontFamily,
                            fontSize = 10.5.sp,
                        )
                    }
                    star.point.key?.let { key ->
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = key.replace("major", "maj").replace("minor", "min"),
                            color = MutedInk,
                            fontFamily = InterFontFamily,
                            fontSize = 10.5.sp,
                        )
                    }
                }
            }
            Spacer(Modifier.width(10.dp))
            PlayButton(accent = star.mood.accent(), label = stringResource(R.string.vibemap_play_song), onClick = onPlay)
        }
    }
}

@Composable
private fun MoodPanel(mood: VibeMood, count: Int, covers: List<String?>, onPlay: () -> Unit) {
    PanelShell {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (covers.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    covers.forEach { cover ->
                        AsyncImage(
                            model = cover?.resize(160, 160),
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.size(50.dp).clip(RoundedCornerShape(12.dp)),
                        )
                    }
                }
                Spacer(Modifier.width(12.dp))
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(mood.labelRes),
                    color = Ink,
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.Bold,
                    fontSize = 18.sp,
                )
                Text(
                    text = stringResource(R.string.vibemap_region_count, count),
                    color = MutedInk,
                    fontFamily = InterFontFamily,
                    fontSize = 11.5.sp,
                )
            }
            PlayButton(accent = mood.accent(), label = stringResource(R.string.vibemap_play_region), onClick = onPlay, enabled = count > 0)
        }
    }
}

@Composable
private fun HintPanel() {
    PanelShell {
        Column(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
            Text(
                text = stringResource(R.string.vibemap_hint),
                color = Ink.copy(alpha = 0.8f),
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.Medium,
                fontSize = 12.sp,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(3.dp))
            Text(
                text = stringResource(R.string.vibemap_scan_hint),
                color = MutedInk,
                fontFamily = InterFontFamily,
                fontSize = 11.sp,
            )
        }
    }
}

@Composable
private fun PanelShell(content: @Composable () -> Unit) {
    val bottomInset = LocalPlayerAwareWindowInsets.current.asPaddingValues().calculateBottomPadding()
    val shape = RoundedCornerShape(24.dp)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 14.dp, end = 14.dp, top = 6.dp, bottom = bottomInset + 10.dp)
            .clip(shape)
            .background(Color(0xFF0C0B1E).copy(alpha = 0.94f))
            .border(
                width = 1.dp,
                brush = Brush.horizontalGradient(listOf(Color(0xFF8FE9FF).copy(alpha = 0.24f), Color(0xFFFF6AD5).copy(alpha = 0.16f), Color.Transparent)),
                shape = shape,
            )
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        content()
    }
}

@Composable
private fun PlayButton(accent: Color, label: String, onClick: () -> Unit, enabled: Boolean = true) {
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(
                Brush.horizontalGradient(
                    listOf(accent, accent.copy(alpha = 0.72f)),
                ),
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painter = painterResource(R.drawable.play),
            contentDescription = null,
            tint = Color(0xFF07060F),
            modifier = Modifier.size(16.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = label,
            color = Color(0xFF07060F),
            fontFamily = InterFontFamily,
            fontWeight = FontWeight.Bold,
            fontSize = 11.5.sp,
        )
    }
}

@Composable
private fun GradientButton(
    text: String,
    accent: Color,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(Brush.horizontalGradient(listOf(accent, Color(0xFFFF6AD5), Color(0xFFB46CFF))))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 22.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            color = Color(0xFF07060F),
            fontFamily = InterFontFamily,
            fontWeight = FontWeight.Bold,
            fontSize = 13.sp,
        )
    }
}

