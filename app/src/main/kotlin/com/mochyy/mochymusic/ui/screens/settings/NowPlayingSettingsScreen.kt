package com.mochyy.mochymusic.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.HighQuality
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.mochyy.mochymusic.R
import com.mochyy.mochymusic.constants.AiFallbackGroqKey
import com.mochyy.mochymusic.constants.AiListenLanguagesKey
import com.mochyy.mochymusic.constants.AiLyricsKey
import com.mochyy.mochymusic.constants.AiProviderKey
import com.mochyy.mochymusic.constants.AiSttModelKey
import com.mochyy.mochymusic.constants.CanvasBestQualityKey
import com.mochyy.mochymusic.constants.CanvasThumbnailAnimationKey
import com.mochyy.mochymusic.constants.CanvasWifiOnlyKey
import com.mochyy.mochymusic.constants.DisableVideoAutoplayKey
import com.mochyy.mochymusic.constants.KeepCanvasesKey
import com.mochyy.mochymusic.constants.IslandLyricsLeadKey
import com.mochyy.mochymusic.constants.NotificationLyricsKey
import com.mochyy.mochymusic.constants.LyricsHighBloomKey
import com.mochyy.mochymusic.constants.LyricsSoftLightKey
import com.mochyy.mochymusic.constants.LyricsMotionStyle
import com.mochyy.mochymusic.constants.LyricsMotionStyleKey
import com.mochyy.mochymusic.constants.LyricsRomanizeAsMainKey
import com.mochyy.mochymusic.constants.PlayVideoBackgroundKey
import com.mochyy.mochymusic.constants.ShowFormatBadgeKey
import com.mochyy.mochymusic.constants.ShowFormatSampleRateKey
import com.mochyy.mochymusic.constants.StudioForVideosKey
import com.mochyy.mochymusic.constants.SyncLyricsToVideoKey
import com.mochyy.mochymusic.constants.VideoQuality
import com.mochyy.mochymusic.constants.VideoQualityKey
import com.mochyy.mochymusic.constants.YouTubeCaptionTranslationKey
import com.mochyy.mochymusic.constants.YtVideoBackgroundLyricsSyncKey
import com.mochyy.mochymusic.floating.rememberFloatingLyricsSwitch
import com.mochyy.mochymusic.lyrics.AiListenLanguages
import com.mochyy.mochymusic.playback.islandLyricsSupported
import com.mochyy.mochymusic.playback.rememberIslandLyricsSwitch
import com.mochyy.mochymusic.ui.component.LocalZoomOutOverlayState
import com.mochyy.mochymusic.ui.screens.settings.appmanager.showSlotSheet
import com.mochyy.mochymusic.ui.component.DefaultPlayerSeekBarSlider
import com.mochyy.mochymusic.ui.component.SettingsHighlight
import com.mochyy.mochymusic.ui.component.SettingsItem
import com.mochyy.mochymusic.ui.component.SubSettingsScaffold
import com.mochyy.mochymusic.ui.component.SubSettingsSearchBar
import com.mochyy.mochymusic.ui.player.SoftLightSupported
import com.mochyy.mochymusic.ui.player.forgetKeptCanvases
import com.mochyy.mochymusic.ui.theme.CircleShape
import com.mochyy.mochymusic.utils.hyperIslandProtocol
import com.mochyy.mochymusic.utils.rememberEnumPreference
import com.mochyy.mochymusic.utils.rememberPreference
import kotlinx.coroutines.launch

const val NowPlayingSettingsRoute = "now_playing_settings"

// what customize answers to when a search or the related row asks for its top bar card
const val TopBarHighlightKey = "Top Bar on player"

// the same for its bottom bar card
const val BottomBarHighlightKey = "Bottom Bar on player"

// settings > now playing: what the open player shows around the song, its badge, lyrics, videos and canvas
@Composable
fun NowPlayingSettingsScreen(navController: NavController) {
    var query by remember { mutableStateOf("") }

    SubSettingsScaffold(
        title = stringResource(R.string.settings_now_playing),
        onBack = { navController.navigateUp() },
        searchBar = { SubSettingsSearchBar(query = query, onQueryChange = { query = it }) },
    ) {
        SettingsSection(stringResource(R.string.settings_on_the_player), badgeItems().matching(query))
        SettingsSection(stringResource(R.string.settings_section_lyrics), lyricsItems().matching(query))
        SettingsSection(stringResource(R.string.settings_section_videos), videoItems().matching(query))
        SettingsSection(stringResource(R.string.settings_section_canvas), canvasItems(navController).matching(query))
        SettingsSection(stringResource(R.string.settings_related), relatedItems(navController).matching(query))
        Spacer(Modifier.height(140.dp))
    }
}

@Composable
private fun badgeItems(): List<SettingsItem> {
    val (formatBadge, onFormatBadgeChange) = rememberPreference(ShowFormatBadgeKey, defaultValue = true)
    val (formatSampleRate, onFormatSampleRateChange) = rememberPreference(ShowFormatSampleRateKey, defaultValue = false)
    return listOf(
        switchItem(
            key = "Audio format badge",
            title = stringResource(R.string.appearance_format_badge),
            icon = painterResource(R.drawable.graphic_eq),
            checked = formatBadge,
            onCheckedChange = onFormatBadgeChange,
        ),
        switchItem(
            key = "Show sample rate",
            title = stringResource(R.string.appearance_sample_rate),
            icon = painterResource(R.drawable.speed),
            checked = formatSampleRate,
            onCheckedChange = onFormatSampleRateChange,
            subOptionOf = formatBadge,
        ),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun lyricsItems(): List<SettingsItem> {
    val (youtubeTranslations, onYoutubeTranslationsChange) = rememberPreference(YouTubeCaptionTranslationKey, defaultValue = true)
    val (syncLyricsToVideo, onSyncLyricsToVideoChange) = rememberPreference(SyncLyricsToVideoKey, defaultValue = true)
    val (aiLyrics, onAiLyricsChange) = rememberPreference(AiLyricsKey, defaultValue = true)
    val (sttModel, onSttModelChange) = rememberPreference(AiSttModelKey, defaultValue = "")
    val (aiProviderRaw, onAiProviderChange) = rememberPreference(AiProviderKey, defaultValue = "")
    val (aiKey, onAiKeyChange) = rememberPreference(com.mochyy.mochymusic.constants.OpenRouterApiKey, defaultValue = "")
    val aiProvider = com.mochyy.mochymusic.api.TranslationProviders.effectiveProvider(aiProviderRaw, aiKey)
    val (fallbackGroqKey, onFallbackGroqKeyChange) = rememberPreference(AiFallbackGroqKey, defaultValue = "")
    val (listenLanguagesRaw, onListenLanguagesChange) = rememberPreference(AiListenLanguagesKey, defaultValue = AiListenLanguages.Default)
    val listenLanguages = AiListenLanguages.parse(listenLanguagesRaw)
    val (romanizeAsMain, onRomanizeAsMainChange) = rememberPreference(LyricsRomanizeAsMainKey, defaultValue = false)
    val (highBloom, onHighBloomChange) = rememberPreference(LyricsHighBloomKey, defaultValue = true)
    val (softLight, onSoftLightChange) = rememberPreference(LyricsSoftLightKey, defaultValue = true)
    val (lyricsStyle) = rememberEnumPreference(LyricsMotionStyleKey, defaultValue = LyricsMotionStyle.MOTION)
    val (floatingLyrics, onFloatingLyricsChange) = rememberFloatingLyricsSwitch()
    val (notificationLyrics, onNotificationLyricsChange) = rememberPreference(NotificationLyricsKey, defaultValue = false)
    val (islandLyrics, onIslandLyricsChange) = rememberIslandLyricsSwitch()
    val (islandLead, onIslandLeadChange) = rememberPreference(IslandLyricsLeadKey, defaultValue = 700)
    val hyperIsland = hyperIslandProtocol(LocalContext.current) >= 3
    return listOf(
        switchItem(
            key = "Translations from YouTube",
            title = stringResource(R.string.settings_youtube_translations),
            icon = painterResource(R.drawable.translate),
            checked = youtubeTranslations,
            onCheckedChange = onYoutubeTranslationsChange,
        ),
        switchItem(
            key = "Sync lyrics to music videos",
            title = stringResource(R.string.settings_sync_lyrics_video),
            icon = painterResource(R.drawable.lyrics),
            checked = syncLyricsToVideo,
            onCheckedChange = onSyncLyricsToVideoChange,
        ),
        switchItem(
            key = "AI lyrics from captions",
            title = stringResource(R.string.settings_ai_lyrics),
            icon = painterResource(R.drawable.sparks),
            checked = aiLyrics,
            onCheckedChange = onAiLyricsChange,
            description = stringResource(R.string.settings_ai_lyrics_desc),
        ),
        // the key and the model are in the row itself instead of behind a tap: there is nothing to miss, and on a
        // phone where the dialog never came up the fields are still reachable
        SettingsItem(
            title = { Text(stringResource(R.string.settings_ai_voice)) },
            highlightKey = "AI listening voice",
            searchText = stringResource(R.string.settings_ai_voice),
            icon = painterResource(R.drawable.sparks),
            iconShape = CircleShape,
            isSubOption = true,
            description = {
                Column(modifier = Modifier.padding(top = 8.dp)) {
                    Text(
                        text = stringResource(R.string.settings_ai_voice_desc),
                        color = Color.White.copy(alpha = 0.66f),
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                    )
                    Spacer(Modifier.height(12.dp))
                    // the provider is what tells the app whose key this is and where to send it; picking it here writes
                    // the same setting translation uses, so the two never disagree about the key
                    Text(
                        text = stringResource(R.string.settings_ai_voice_provider),
                        color = Color.White.copy(alpha = 0.8f),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                    ) {
                        com.mochyy.mochymusic.api.SpeechToText.listeningProviders
                            .map { com.mochyy.mochymusic.api.TranslationProviders.of(it) }
                            .forEach { provider ->
                                val selected = provider.id == aiProvider
                                Text(
                                    text = provider.label,
                                    color = if (selected) Color.Black else Color.White.copy(alpha = 0.82f),
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(50))
                                        .background(if (selected) Color.White else Color.White.copy(alpha = 0.13f))
                                        .clickable { onAiProviderChange(provider.id) }
                                        .padding(horizontal = 12.dp, vertical = 7.dp),
                                )
                            }
                    }
                    Spacer(Modifier.height(12.dp))
                    // the languages are picked by hand instead of letting the model guess: a Vietnamese cover of a
                    // Chinese song, or an English title over Vietnamese singing, used to be heard in the wrong language
                    Text(
                        text = stringResource(R.string.settings_ai_voice_languages),
                        color = Color.White.copy(alpha = 0.8f),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.settings_ai_voice_languages_desc),
                        color = Color.White.copy(alpha = 0.55f),
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                    )
                    Spacer(Modifier.height(6.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        AiListenLanguages.options.forEach { option ->
                            val selected = option.code in listenLanguages
                            Text(
                                text = option.label,
                                color = if (selected) Color.Black else Color.White.copy(alpha = 0.82f),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(if (selected) Color.White else Color.White.copy(alpha = 0.13f))
                                    .clickable {
                                        val updated = when {
                                            !selected -> listenLanguages + option.code
                                            // one language always stays picked: an empty pick would leave the model guessing
                                            listenLanguages.size > 1 -> listenLanguages - option.code
                                            else -> listenLanguages
                                        }
                                        if (updated != listenLanguages) {
                                            onListenLanguagesChange(AiListenLanguages.serialize(updated))
                                        }
                                    }
                                    .padding(horizontal = 12.dp, vertical = 7.dp),
                            )
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(
                        value = aiKey,
                        onValueChange = { onAiKeyChange(it.trim()) },
                        label = { Text(stringResource(R.string.settings_ai_voice_key)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    // a key pasted from another provider is the most common mix-up, the prefix gives it away
                    val keyHint = when {
                        aiKey.startsWith("AIza") && aiProvider != "Gemini" ->
                            stringResource(R.string.settings_ai_voice_key_google)
                        aiKey.startsWith("sk-or-") && aiProvider != "OpenRouter" ->
                            stringResource(R.string.settings_ai_voice_key_openrouter)
                        aiKey.startsWith("gsk_") && aiProvider != "Groq" ->
                            stringResource(R.string.settings_ai_voice_key_groq)
                        else -> null
                    }
                    if (keyHint != null) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = keyHint,
                            color = Color(0xFFFFC46B),
                            fontSize = 11.sp,
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = sttModel,
                        onValueChange = { onSttModelChange(it.trim()) },
                        label = { Text(stringResource(R.string.settings_ai_voice_model)) },
                        placeholder = { Text(com.mochyy.mochymusic.api.SpeechToText.defaultModel(aiProvider)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    // Gemini Transcribe 1 is the main listener; a second Groq key lets the same slice be heard there
                    // when Gemini is rate-limited or out of daily requests, without touching the main provider setting
                    if (aiProvider == "Gemini") {
                        Spacer(Modifier.height(10.dp))
                        OutlinedTextField(
                            value = fallbackGroqKey,
                            onValueChange = { onFallbackGroqKeyChange(it.trim()) },
                            label = { Text(stringResource(R.string.settings_ai_voice_fallback_key)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.settings_ai_voice_fallback_desc),
                            color = Color.White.copy(alpha = 0.55f),
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                        )
                        if (fallbackGroqKey.isNotBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = stringResource(
                                    R.string.settings_ai_voice_fallback_using,
                                    com.mochyy.mochymusic.api.SpeechToText.defaultModel("Groq"),
                                ),
                                color = Color.White.copy(alpha = 0.55f),
                                fontSize = 11.sp,
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(
                            R.string.settings_ai_voice_using,
                            com.mochyy.mochymusic.api.TranslationProviders.of(aiProvider).label,
                            com.mochyy.mochymusic.api.SpeechToText.modelFor(aiProvider, sttModel),
                        ),
                        color = Color.White.copy(alpha = 0.55f),
                        fontSize = 11.sp,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.settings_ai_voice_saved),
                        color = Color.White.copy(alpha = 0.55f),
                        fontSize = 11.sp,
                    )
                }
            },
        ),
        switchItem(
            key = "Romanisation as the main line",
            title = stringResource(R.string.settings_romanize_as_main),
            icon = painterResource(R.drawable.lyrics),
            checked = romanizeAsMain,
            onCheckedChange = onRomanizeAsMainChange,
        ),
        // only the shaded lyric styles have a bloom to make softer
        switchItem(
            key = "High quality bloom",
            title = stringResource(R.string.appearance_bloom),
            icon = painterResource(R.drawable.sparks),
            checked = highBloom,
            onCheckedChange = onHighBloomChange,
            visible = lyricsStyle.shaded,
        ),
        // the blend needs android 10, older phones never see it
        switchItem(
            key = "Tinted lyrics",
            title = stringResource(R.string.appearance_lyrics_soft_light),
            icon = painterResource(R.drawable.palette),
            checked = softLight,
            onCheckedChange = onSoftLightChange,
            visible = SoftLightSupported,
        ),
        switchItem(
            key = "Floating lyrics overlay bubble",
            title = stringResource(R.string.settings_floating_lyrics),
            icon = painterResource(R.drawable.lyrics),
            checked = floatingLyrics,
            onCheckedChange = onFloatingLyricsChange,
        ),
        switchItem(
            key = "Lyrics in the notification",
            title = stringResource(R.string.settings_notification_lyrics),
            icon = painterResource(R.drawable.lyrics),
            checked = notificationLyrics,
            onCheckedChange = onNotificationLyricsChange,
        ),
        switchItem(
            key = "Lyrics on the island",
            title = stringResource(R.string.settings_island_lyrics),
            icon = painterResource(R.drawable.lyrics),
            checked = islandLyrics,
            onCheckedChange = onIslandLyricsChange,
            visible = islandLyricsSupported(LocalContext.current),
        ),
        // only hyperos's super island lags behind the song enough to need a head start
        SettingsItem(
            title = { ValueTitle(stringResource(R.string.settings_island_lyrics_lead), "$islandLead ms") },
            highlightKey = "Show island lines early",
            searchText = stringResource(R.string.settings_island_lyrics_lead),
            description = {
                DefaultPlayerSeekBarSlider(
                    value = islandLead.toFloat(),
                    onValueChange = { onIslandLeadChange(it.toInt()) },
                    valueRange = 0f..1500f,
                    steps = 14,
                    modifier = Modifier.padding(top = 8.dp),
                )
            },
            icon = painterResource(R.drawable.speed),
            iconShape = CircleShape,
            isVisible = hyperIsland && islandLyrics,
            isSubOption = true,
        ),
    )
}

@Composable
private fun videoItems(): List<SettingsItem> {
    val (playVideoBackground, onPlayVideoBackgroundChange) = rememberPreference(PlayVideoBackgroundKey, defaultValue = false)
    val (lyricsSync, onLyricsSyncChange) = rememberPreference(YtVideoBackgroundLyricsSyncKey, defaultValue = true)
    val (disableVideoAutoplay, onDisableVideoAutoplayChange) = rememberPreference(DisableVideoAutoplayKey, defaultValue = false)
    val (studioForVideos, onStudioForVideosChange) = rememberPreference(StudioForVideosKey, defaultValue = false)
    return listOf(
        switchItem(
            key = "Always enable Youtube background",
            title = stringResource(R.string.appearance_youtube_background),
            icon = painterResource(R.drawable.slow_motion_video),
            checked = playVideoBackground,
            onCheckedChange = onPlayVideoBackgroundChange,
        ),
        // right under the background switch it belongs to, a sub row only joins the row just above it
        switchItem(
            key = "Timestamp matching",
            title = stringResource(R.string.appearance_timestamp_matching),
            icon = painterResource(R.drawable.lyrics),
            checked = lyricsSync,
            onCheckedChange = onLyricsSyncChange,
            subOptionOf = playVideoBackground,
        ),
        videoQualityItem(),
        switchItem(
            key = "Disable auto-playing YouTube video",
            title = stringResource(R.string.settings_disable_video_autoplay),
            icon = painterResource(R.drawable.slow_motion_video),
            checked = disableVideoAutoplay,
            onCheckedChange = onDisableVideoAutoplayChange,
        ),
        switchItem(
            key = "Studio version for music videos",
            title = stringResource(R.string.settings_studio_for_videos),
            icon = painterResource(R.drawable.music_note),
            checked = studioForVideos,
            onCheckedChange = onStudioForVideosChange,
        ),
    )
}

// how sharp youtube videos play, on the cover and in the full video mode
@Composable
private fun videoQualityItem(): SettingsItem {
    val (quality, onQuality) = rememberEnumPreference(VideoQualityKey, defaultValue = VideoQuality.AUTO)
    val overlay = LocalZoomOutOverlayState.current
    val title = stringResource(R.string.video_quality)
    return SettingsItem(
        title = { Text(title) },
        highlightKey = "Video quality",
        descriptionText = videoQualityName(quality),
        searchText = title,
        icon = rememberVectorPainter(Icons.Rounded.HighQuality),
        iconShape = CircleShape,
        onClick = { overlay.showVideoQualitySheet(selected = quality, onSelect = onQuality) },
    )
}

@Composable
private fun canvasItems(navController: NavController): List<SettingsItem> {
    val (canvasEnabled, onCanvasEnabledChange) = rememberPreference(CanvasThumbnailAnimationKey, defaultValue = true)
    val (canvasWifiOnly, onCanvasWifiOnlyChange) = rememberPreference(CanvasWifiOnlyKey, defaultValue = true)
    val (canvasBest, onCanvasBestChange) = rememberPreference(CanvasBestQualityKey, defaultValue = true)
    val (keepCanvases, onKeepCanvasesChange) = rememberPreference(KeepCanvasesKey, defaultValue = true)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // the canvas sources are the app graph's canvas slot, sorted and paused in its sheet
    val appManager: com.mochyy.mochymusic.viewmodels.AppManagerViewModel = androidx.hilt.navigation.compose.hiltViewModel()
    val slots by appManager.slots.collectAsState()
    val overlay = LocalZoomOutOverlayState.current
    val canvasRows = slots[com.mochyy.mochymusic.modules.graph.Slot.Canvas]?.rows.orEmpty()
    return listOf(
        switchItem(
            key = "Enable animated canvas",
            title = stringResource(R.string.appearance_canvas),
            icon = painterResource(R.drawable.sparks),
            checked = canvasEnabled,
            onCheckedChange = onCanvasEnabledChange,
        ),
        linkItem(
            key = "Canvas order",
            title = stringResource(R.string.canvas_providers),
            value = canvasRows.filterNot { it.paused }.joinToString(" → ") { it.name },
            icon = painterResource(R.drawable.sparks),
            onClick = {
                overlay.showSlotSheet(
                    com.mochyy.mochymusic.modules.graph.Slot.Canvas,
                    appManager,
                    onOpenModule = { id -> navController.navigate(com.mochyy.mochymusic.ui.screens.settings.modules.moduleRoute(id)) },
                    onOpenGraph = { navController.navigate(com.mochyy.mochymusic.ui.screens.settings.appmanager.appManagerRoute(com.mochyy.mochymusic.modules.graph.Slot.Canvas)) },
                )
            },
            visible = canvasEnabled,
            isSubOption = true,
        ),
        switchItem(
            key = "Canvas on Wi-Fi only",
            title = stringResource(R.string.appearance_canvas_wifi),
            icon = painterResource(R.drawable.wifi_proxy),
            checked = canvasWifiOnly,
            onCheckedChange = onCanvasWifiOnlyChange,
            subOptionOf = canvasEnabled,
        ),
        switchItem(
            key = "Sharpest animated covers",
            title = stringResource(R.string.canvas_best_quality),
            icon = rememberVectorPainter(Icons.Rounded.HighQuality),
            checked = canvasBest,
            onCheckedChange = onCanvasBestChange,
            subOptionOf = canvasEnabled,
        ),
        switchItem(
            key = "Keep animated covers",
            title = stringResource(R.string.canvas_keep),
            icon = painterResource(R.drawable.cached),
            checked = keepCanvases,
            onCheckedChange = { on ->
                onKeepCanvasesChange(on)
                // off frees the space at once instead of leaving the old covers behind
                if (!on) scope.launch { forgetKeptCanvases(context) }
            },
            subOptionOf = canvasEnabled,
        ),
    )
}

// how the player looks lives in customize, these take people to the right card there
@Composable
private fun relatedItems(navController: NavController): List<SettingsItem> {
    val openCustomise = { key: String ->
        SettingsHighlight.pending = key
        navController.navigate("customisation_settings")
    }
    return listOf(
        linkItem(
            key = "Lyrics animation style",
            title = stringResource(R.string.appearance_lyrics_animation),
            icon = painterResource(R.drawable.lyrics),
            onClick = { openCustomise("Lyrics animation") },
        ),
        linkItem(
            key = "Hide Top Bar status bar player",
            title = stringResource(R.string.settings_hide_top_bar),
            icon = painterResource(R.drawable.tune),
            onClick = { openCustomise(TopBarHighlightKey) },
        ),
        linkItem(
            key = "Hide Bottom Bar navigation bar player",
            title = stringResource(R.string.settings_hide_bottom_bar),
            icon = painterResource(R.drawable.tune),
            onClick = { openCustomise(BottomBarHighlightKey) },
        ),
    )
}
