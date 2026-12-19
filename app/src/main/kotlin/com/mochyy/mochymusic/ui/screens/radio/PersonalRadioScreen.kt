// the personal station screen: pick a dj, decide how much it talks and how hard it steers, then hand it the room

package com.mochyy.mochymusic.ui.screens.radio

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import android.content.Intent
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import coil3.compose.AsyncImage
import com.mochyy.mochymusic.LocalDatabase
import com.mochyy.mochymusic.LocalPlayerConnection
import com.mochyy.mochymusic.R
import com.mochyy.mochymusic.constants.DjChattinessKey
import com.mochyy.mochymusic.constants.DjInterventionKey
import com.mochyy.mochymusic.constants.DjPersonaKey
import com.mochyy.mochymusic.db.entities.Song
import com.mochyy.mochymusic.playback.radio.DjVoice
import com.mochyy.mochymusic.radio.DjChattiness
import com.mochyy.mochymusic.radio.DjIntervention
import com.mochyy.mochymusic.radio.DjPersona
import com.mochyy.mochymusic.radio.PersonalRadioQueue
import com.mochyy.mochymusic.radio.RadioConfig
import com.mochyy.mochymusic.radio.RadioPicker
import com.mochyy.mochymusic.radio.voice.DjSpeakerPhase
import com.mochyy.mochymusic.radio.voice.DjVoiceEngine
import com.mochyy.mochymusic.ui.theme.InterFontFamily
import com.mochyy.mochymusic.ui.utils.resize
import com.mochyy.mochymusic.ui.utils.stableSystemBars
import com.mochyy.mochymusic.utils.rememberPreference
import com.mochyy.mochymusic.vibe.VibePoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.sin

private val StationInk = Color(0xFFF6EFFF)
private val StationMuted = Color(0xFFA79EC4)

@Composable
fun PersonalRadioScreen(navController: NavController) {
    val database = LocalDatabase.current
    val connection = LocalPlayerConnection.current
    val scope = rememberCoroutineScope()
    val songs by database.songsByRowIdAsc().collectAsState(initial = emptyList())
    val onAir by produceState(initialValue = false, connection) {
        connection?.personalRadioActive?.collect { value = it }
    }
    val djLine by produceState<String?>(initialValue = null, connection) {
        connection?.djLine?.collect { value = it }
    }
    val voiceStatus by produceState(initialValue = DjVoice.Status.IDLE, connection) {
        connection?.djVoiceStatus?.collect { value = it }
    }
    val voiceSettings = rememberDjRadioSettings()
    val djPhase by collectFlowState(connection?.djPhase, DjSpeakerPhase.IDLE)
    val djActiveVoice by collectFlowState<String?>(connection?.djActiveVoice, null)
    val context = LocalContext.current
    fun openVoiceSettings() {
        val intent = Intent("com.android.settings.TTS_SETTINGS")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }
    fun openVoiceStudio() {
        navController.navigate(RadioVoiceSettingsRoute)
    }
    val voice = voiceSettings.voice
    val voiceDepth = voiceSettings.depth
    val voiceProblem = voice.missingReason() != null
    // only the phone voice being the primary engine warrants the system-TTS notice; a working remote
    // voice does not need its optional fallback installed
    val needsAndroidVoice = voice.engine == DjVoiceEngine.ANDROID

    val personaState = rememberPreference(DjPersonaKey, defaultValue = DjPersona.MOC.name)
    val talkState = rememberPreference(DjChattinessKey, defaultValue = DjChattiness.BALANCED.level)
    val steerState = rememberPreference(DjInterventionKey, defaultValue = DjIntervention.MEDIUM.level)

    val persona = DjPersona.entries.firstOrNull { it.name == personaState.value } ?: DjPersona.MOC
    val chattiness = DjChattiness.of(talkState.value)
    val intervention = DjIntervention.of(steerState.value)
    val config = remember(persona, chattiness, intervention) {
        RadioConfig(persona = persona, chattiness = chattiness, intervention = intervention)
    }

    var vibes by remember { mutableStateOf<Map<String, VibePoint>>(emptyMap()) }
    var previewNonce by remember { mutableIntStateOf(0) }
    var startRequested by remember { mutableStateOf(false) }

    LaunchedEffect(songs, connection) {
        val player = connection ?: return@LaunchedEffect
        if (songs.isEmpty()) return@LaunchedEffect
        val cached = runCatching { player.cachedVibes(songs.map { it.id }) }.getOrDefault(emptyMap())
        if (cached.isNotEmpty()) vibes = cached
    }

    val preview by produceState(initialValue = emptyList<Song>(), songs, vibes, config, previewNonce) {
        value = if (songs.isEmpty()) {
            emptyList()
        } else {
            withContext(Dispatchers.Default) {
                runCatching { RadioPicker(songs, vibes, config).next(5) }.getOrDefault(emptyList())
            }
        }
    }

    fun startStation() {
        val player = connection ?: return
        if (songs.isEmpty()) return
        player.playQueue(PersonalRadioQueue(database, config, vibes))
    }

    val transition = rememberInfiniteTransition(label = "station")
    val pulse by transition.animateFloat(
        initialValue = 0f,
        targetValue = (2 * PI).toFloat(),
        animationSpec = infiniteRepeatable(tween(6_000, easing = LinearEasing), RepeatMode.Restart),
        label = "pulse",
    )

    Box(modifier = Modifier.fillMaxSize().background(Color(0xFF090512))) {
        // a slow neon wash behind everything, tinted by the chosen dj
        Canvas(modifier = Modifier.fillMaxSize()) {
            val tint = persona.color
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(tint.copy(alpha = 0.26f), Color.Transparent),
                    center = Offset(size.width * (0.18f + 0.05f * sin(pulse * 0.4f)), size.height * 0.10f),
                    radius = size.width * 0.85f,
                ),
                radius = size.width * 0.85f,
                center = Offset(size.width * 0.18f, size.height * 0.10f),
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(Color(0xFF4C1D95).copy(alpha = 0.30f), Color.Transparent),
                    center = Offset(size.width * 0.92f, size.height * 0.42f),
                    radius = size.width * 0.7f,
                ),
                radius = size.width * 0.7f,
                center = Offset(size.width * 0.92f, size.height * 0.42f),
            )
        }

        val topInset = WindowInsets.stableSystemBars.asPaddingValues().calculateTopPadding()
        val bottomInset = com.mochyy.mochymusic.LocalPlayerAwareWindowInsets.current
            .asPaddingValues()
            .calculateBottomPadding()

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(top = topInset + 6.dp, bottom = bottomInset + 132.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 10.dp, end = 16.dp),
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
                        tint = StationInk.copy(alpha = 0.86f),
                        modifier = Modifier.size(21.dp),
                    )
                }
                Column(modifier = Modifier.weight(1f).padding(start = 4.dp)) {
                    Text(
                        text = stringResource(R.string.myradio_title),
                        color = StationInk,
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.Bold,
                        fontSize = 24.sp,
                        letterSpacing = (-0.4).sp,
                    )
                    Text(
                        text = stringResource(R.string.myradio_subtitle),
                        color = StationMuted,
                        fontFamily = InterFontFamily,
                        fontSize = 11.5.sp,
                        lineHeight = 15.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (onAir) {
                    OnAirBadge(pulse = pulse)
                }
            }

            if (onAir && djLine != null) {
                DjBubble(line = djLine.orEmpty(), accent = persona.color)
            }

            if (onAir && chattiness.level > 0) {
                if (voiceProblem) {
                    VoiceNotice(
                        accent = persona.color,
                        text = stringResource(R.string.myradio_voice_problem_notice),
                        actionText = stringResource(R.string.myradio_voice_open_settings),
                        onOpenSettings = ::openVoiceStudio,
                    )
                } else if (needsAndroidVoice && voiceStatus == DjVoice.Status.UNAVAILABLE) {
                    VoiceNotice(
                        accent = persona.color,
                        text = stringResource(R.string.myradio_no_voice),
                        actionText = stringResource(R.string.myradio_open_tts),
                        onOpenSettings = ::openVoiceSettings,
                    )
                }
            }

            VoiceStudioCard(
                voiceLabel = voice.displayLabel(),
                styleLabel = stringResource(voice.style.labelRes()),
                intensity = voice.intensity,
                depthLabel = stringResource(voiceDepth.labelRes()),
                accent = persona.color,
                phase = djPhase,
                activeVoice = djActiveVoice,
                missing = voiceProblem,
                onClick = ::openVoiceStudio,
            )

            SectionLabel(text = stringResource(R.string.myradio_dj))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                DjPersona.entries.forEach { option ->
                    PersonaCard(
                        persona = option,
                        selected = option == persona,
                        onSelect = {
                            personaState.value = option.name
                            previewNonce++
                        },
                    )
                }
            }

            SectionLabel(text = stringResource(R.string.myradio_talk))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DjChattiness.entries.forEach { option ->
                    TalkPill(
                        label = stringResource(option.labelRes()),
                        selected = option == chattiness,
                        accent = persona.color,
                        onClick = {
                            talkState.value = option.level
                            previewNonce++
                        },
                    )
                }
            }

            SectionLabel(text = stringResource(R.string.myradio_intervention))
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DjIntervention.entries.forEach { option ->
                    InterventionPill(
                        label = stringResource(option.labelRes()),
                        selected = option == intervention,
                        accent = persona.color,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            steerState.value = option.level
                            previewNonce++
                        },
                    )
                }
            }
            Text(
                text = stringResource(
                    when (intervention) {
                        DjIntervention.LIGHT -> R.string.myradio_intervention_light_desc
                        DjIntervention.MEDIUM -> R.string.myradio_intervention_medium_desc
                        DjIntervention.DEEP -> R.string.myradio_intervention_deep_desc
                    },
                ),
                color = StationMuted,
                fontFamily = InterFontFamily,
                fontSize = 11.5.sp,
                lineHeight = 16.sp,
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 8.dp),
            )

            SectionLabel(text = stringResource(R.string.myradio_preview))
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                if (preview.isEmpty()) {
                    Text(
                        text = stringResource(R.string.myradio_empty),
                        color = StationMuted,
                        fontFamily = InterFontFamily,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(vertical = 10.dp),
                    )
                } else {
                    preview.forEachIndexed { index, song ->
                        PreviewRow(
                            index = index + 1,
                            song = song,
                            accent = persona.color,
                            onClick = {
                                val player = connection ?: return@PreviewRow
                                player.playQueue(PersonalRadioQueue(database, config, vibes, startSongId = song.id))
                            },
                        )
                    }
                }
            }

            StartButton(
                text = stringResource(if (onAir) R.string.myradio_restart else R.string.myradio_start),
                accent = persona.color,
                enabled = songs.isNotEmpty() && !startRequested,
                onClick = {
                    startRequested = true
                    scope.launch {
                        runCatching { startStation() }
                        startRequested = false
                    }
                },
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 18.dp),
            )

            Text(
                text = stringResource(R.string.myradio_learn),
                color = StationMuted.copy(alpha = 0.78f),
                fontFamily = InterFontFamily,
                fontSize = 11.sp,
                lineHeight = 15.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(start = 28.dp, end = 28.dp, top = 14.dp),
            )
        }
    }
}

private fun DjChattiness.labelRes(): Int = when (this) {
    DjChattiness.OFF -> R.string.myradio_talk_off
    DjChattiness.RARE -> R.string.myradio_talk_rare
    DjChattiness.BALANCED -> R.string.myradio_talk_normal
    DjChattiness.CHATTY -> R.string.myradio_talk_chatty
}

private fun DjIntervention.labelRes(): Int = when (this) {
    DjIntervention.LIGHT -> R.string.myradio_intervention_light
    DjIntervention.MEDIUM -> R.string.myradio_intervention_medium
    DjIntervention.DEEP -> R.string.myradio_intervention_deep
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text.uppercase(),
        color = StationMuted,
        fontFamily = InterFontFamily,
        fontWeight = FontWeight.Bold,
        fontSize = 10.5.sp,
        letterSpacing = 1.3.sp,
        modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 22.dp, bottom = 9.dp),
    )
}

@Composable
private fun OnAirBadge(pulse: Float) {
    val alpha = 0.55f + 0.45f * (0.5f + 0.5f * sin(pulse))
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(Color(0xFFFF3D6E).copy(alpha = 0.16f))
            .border(1.dp, Color(0xFFFF6C92).copy(alpha = 0.42f), CircleShape)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(Color(0xFFFF5B8A).copy(alpha = alpha)))
        Spacer(Modifier.width(6.dp))
        Text(
            text = stringResource(R.string.myradio_active),
            color = Color(0xFFFFB2C6),
            fontFamily = InterFontFamily,
            fontWeight = FontWeight.Bold,
            fontSize = 9.5.sp,
            letterSpacing = 1.1.sp,
        )
    }
}

@Composable
private fun DjBubble(line: String, accent: Color) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 12.dp)
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(18.dp))
            .background(Color.White.copy(alpha = 0.045f))
            .border(1.dp, accent.copy(alpha = 0.20f), androidx.compose.foundation.shape.RoundedCornerShape(18.dp))
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(26.dp)
                .clip(CircleShape)
                .background(accent.copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(R.drawable.radio),
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(14.dp),
            )
        }
        Spacer(Modifier.width(10.dp))
        Column {
            Text(
                text = stringResource(R.string.myradio_dj_says),
                color = accent.copy(alpha = 0.85f),
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.Bold,
                fontSize = 9.sp,
                letterSpacing = 1.sp,
            )
            Text(
                text = line,
                color = StationInk.copy(alpha = 0.92f),
                fontFamily = InterFontFamily,
                fontSize = 12.5.sp,
                lineHeight = 17.sp,
            )
        }
    }
}

@Composable
private fun VoiceNotice(
    accent: Color,
    text: String,
    actionText: String,
    onOpenSettings: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 10.dp)
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(16.dp))
            .background(Color(0xFFFF6C92).copy(alpha = 0.07f))
            .border(1.dp, Color(0xFFFFC46B).copy(alpha = 0.26f), androidx.compose.foundation.shape.RoundedCornerShape(16.dp))
            .padding(horizontal = 13.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = text,
            color = StationInk.copy(alpha = 0.82f),
            fontFamily = InterFontFamily,
            fontSize = 11.5.sp,
            lineHeight = 16.sp,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(10.dp))
        Box(
            modifier = Modifier
                .clip(CircleShape)
                .background(accent.copy(alpha = 0.16f))
                .border(1.dp, accent.copy(alpha = 0.38f), CircleShape)
                .clickable(onClick = onOpenSettings)
                .padding(horizontal = 11.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = actionText,
                color = accent,
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.Bold,
                fontSize = 10.sp,
            )
        }
    }
}

@Composable
private fun VoiceStudioCard(
    voiceLabel: String,
    styleLabel: String,
    intensity: Int,
    depthLabel: String,
    accent: Color,
    phase: DjSpeakerPhase,
    activeVoice: String?,
    missing: Boolean,
    onClick: () -> Unit,
) {
    val shape = androidx.compose.foundation.shape.RoundedCornerShape(18.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 12.dp)
            .clip(shape)
            .background(Color.White.copy(alpha = 0.045f))
            .border(
                1.dp,
                if (missing) Color(0xFFFFC46B).copy(alpha = 0.38f) else accent.copy(alpha = 0.22f),
                shape,
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 13.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(CircleShape)
                .background(accent.copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(R.drawable.radio),
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(17.dp),
            )
        }
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.myradio_voice_card_title).uppercase(),
                color = accent.copy(alpha = 0.85f),
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.Bold,
                fontSize = 9.sp,
                letterSpacing = 1.sp,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = voiceLabel,
                color = StationInk,
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = 13.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = stringResource(
                    R.string.myradio_voice_card_summary,
                    styleLabel,
                    intensity,
                    depthLabel,
                ),
                color = StationMuted,
                fontFamily = InterFontFamily,
                fontSize = 10.5.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (phase != DjSpeakerPhase.IDLE) {
                Spacer(Modifier.height(4.dp))
                val status = when {
                    phase == DjSpeakerPhase.SYNTHESIZING ->
                        stringResource(R.string.myradio_voice_preparing)
                    activeVoice != null ->
                        stringResource(R.string.myradio_voice_speaking_by, activeVoice)
                    else -> stringResource(R.string.myradio_voice_speaking)
                }
                Text(
                    text = status,
                    color = accent,
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.Bold,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            } else if (missing) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.myradio_voice_not_ready),
                    color = Color(0xFFFFC46B),
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.Bold,
                    fontSize = 10.sp,
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        Text(
            text = stringResource(R.string.myradio_voice_card_change),
            color = accent,
            fontFamily = InterFontFamily,
            fontWeight = FontWeight.Bold,
            fontSize = 11.sp,
        )
    }
}

@Composable
private fun PersonaCard(
    persona: DjPersona,
    selected: Boolean,
    onSelect: () -> Unit,
) {
    val scale by animateFloatAsState(
        targetValue = if (selected) 1f else 0.965f,
        animationSpec = spring(dampingRatio = 0.7f, stiffness = Spring.StiffnessMediumLow),
        label = "persona-scale",
    )
    val borderColor by animateColorAsState(
        targetValue = if (selected) persona.color.copy(alpha = 0.9f) else Color.White.copy(alpha = 0.07f),
        animationSpec = tween(240),
        label = "persona-border",
    )
    val transition = rememberInfiniteTransition(label = "persona")
    val wave by transition.animateFloat(
        initialValue = 0f,
        targetValue = (2 * PI).toFloat(),
        animationSpec = infiniteRepeatable(tween(2_800, easing = LinearEasing), RepeatMode.Restart),
        label = "wave",
    )
    Box(
        modifier = Modifier
            .width(150.dp)
            .height(158.dp)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(22.dp))
            .background(
                Brush.verticalGradient(
                    listOf(
                        lerp(Color(0xFF15102A), persona.color, if (selected) 0.22f else 0.08f),
                        Color(0xFF0B0818),
                    ),
                ),
            )
            .border(1.dp, borderColor, androidx.compose.foundation.shape.RoundedCornerShape(22.dp))
            .clickable(onClick = onSelect),
    ) {
        Canvas(modifier = Modifier.fillMaxWidth().height(56.dp).padding(top = 12.dp)) {
            val count = 13
            val bar = 2.dp.toPx()
            val gap = 3.5.dp.toPx()
            val total = count * bar + (count - 1) * gap
            val startX = (size.width - total) / 2f
            repeat(count) { i ->
                val height = size.height * (0.24f + 0.7f * (0.5f + 0.5f * sin(wave + i * 0.72f)))
                val x = startX + i * (bar + gap)
                drawLine(
                    brush = Brush.verticalGradient(
                        listOf(persona.color, persona.color.copy(alpha = 0.18f)),
                        startY = (size.height - height) / 2f,
                        endY = (size.height + height) / 2f,
                    ),
                    start = Offset(x + bar / 2f, (size.height - height) / 2f),
                    end = Offset(x + bar / 2f, (size.height + height) / 2f),
                    strokeWidth = bar,
                )
            }
        }
        Column(modifier = Modifier.align(Alignment.BottomStart).padding(13.dp)) {
            Text(
                text = persona.displayName,
                color = StationInk,
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.Bold,
                fontSize = 19.sp,
                letterSpacing = (-0.3).sp,
            )
            Spacer(Modifier.height(3.dp))
            Text(
                text = persona.tagline,
                color = if (selected) persona.color.copy(alpha = 0.9f) else StationMuted,
                fontFamily = InterFontFamily,
                fontSize = 10.5.sp,
                lineHeight = 13.sp,
                maxLines = 2,
            )
        }
        if (selected) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(10.dp)
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(persona.color),
            )
        }
    }
}

@Composable
private fun TalkPill(
    label: String,
    selected: Boolean,
    accent: Color,
    onClick: () -> Unit,
) {
    val background by animateColorAsState(
        targetValue = if (selected) accent.copy(alpha = 0.18f) else Color.White.copy(alpha = 0.05f),
        animationSpec = tween(200),
        label = "talk-bg",
    )
    val border by animateColorAsState(
        targetValue = if (selected) accent.copy(alpha = 0.65f) else Color.White.copy(alpha = 0.07f),
        animationSpec = tween(200),
        label = "talk-border",
    )
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(background)
            .border(1.dp, border, CircleShape)
            .clickable(onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 9.dp),
    ) {
        Text(
            text = label,
            color = if (selected) StationInk else StationMuted,
            fontFamily = InterFontFamily,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            fontSize = 12.sp,
        )
    }
}

@Composable
private fun InterventionPill(
    label: String,
    selected: Boolean,
    accent: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val background by animateColorAsState(
        targetValue = if (selected) accent.copy(alpha = 0.16f) else Color.White.copy(alpha = 0.04f),
        animationSpec = tween(200),
        label = "steer-bg",
    )
    val border by animateColorAsState(
        targetValue = if (selected) accent.copy(alpha = 0.6f) else Color.White.copy(alpha = 0.07f),
        animationSpec = tween(200),
        label = "steer-border",
    )
    Box(
        modifier = modifier
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(14.dp))
            .background(background)
            .border(1.dp, border, androidx.compose.foundation.shape.RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 11.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (selected) StationInk else StationMuted,
            fontFamily = InterFontFamily,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            fontSize = 12.sp,
        )
    }
}

@Composable
private fun PreviewRow(
    index: Int,
    song: Song,
    accent: Color,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = index.toString().padStart(2, '0'),
            color = accent.copy(alpha = 0.7f),
            fontFamily = InterFontFamily,
            fontWeight = FontWeight.Bold,
            fontSize = 10.sp,
            modifier = Modifier.width(24.dp),
        )
        AsyncImage(
            model = song.song.thumbnailUrl?.resize(120, 120),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.size(38.dp).clip(androidx.compose.foundation.shape.RoundedCornerShape(10.dp)),
        )
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = song.song.title,
                color = StationInk.copy(alpha = 0.92f),
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.Medium,
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = song.artists.joinToString { it.name }.ifBlank { song.song.albumName.orEmpty() },
                color = StationMuted,
                fontFamily = InterFontFamily,
                fontSize = 10.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun StartButton(
    text: String,
    accent: Color,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(18.dp))
            .background(
                Brush.horizontalGradient(
                    listOf(accent, lerp(accent, Color(0xFFFF4FD8), 0.55f), Color(0xFF8B7BFF)),
                ),
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 15.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                painter = painterResource(R.drawable.play),
                contentDescription = null,
                tint = Color(0xFF0A0614),
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = text,
                color = Color(0xFF0A0614),
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp,
                letterSpacing = 0.1.sp,
            )
        }
    }
}
