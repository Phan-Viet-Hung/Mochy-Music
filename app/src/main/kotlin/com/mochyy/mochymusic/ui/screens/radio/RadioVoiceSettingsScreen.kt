// the voice studio for "your own station": pick a speech engine, configure its key/endpoint,
// choose or type a voice, shape the reading style and emotion, set how deep the DJ steps into
// each song, and audition the whole setup before the station uses it

package com.mochyy.mochymusic.ui.screens.radio

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.mochyy.mochymusic.LocalPlayerConnection
import com.mochyy.mochymusic.R
import com.mochyy.mochymusic.constants.AiProviderKey
import com.mochyy.mochymusic.constants.DjTalkDepthKey
import com.mochyy.mochymusic.constants.DjVoiceAzureKey
import com.mochyy.mochymusic.constants.DjVoiceBaseUrlKey
import com.mochyy.mochymusic.constants.DjVoiceCustomKey
import com.mochyy.mochymusic.constants.DjVoiceElevenLabsKey
import com.mochyy.mochymusic.constants.DjVoiceEngineKey
import com.mochyy.mochymusic.constants.DjVoiceFallbackKey
import com.mochyy.mochymusic.constants.DjVoiceGeminiKey
import com.mochyy.mochymusic.constants.DjVoiceGroqKey
import com.mochyy.mochymusic.constants.DjVoiceGroupIdKey
import com.mochyy.mochymusic.constants.DjVoiceIdKey
import com.mochyy.mochymusic.constants.DjVoiceIntensityKey
import com.mochyy.mochymusic.constants.DjVoiceMiniMaxKey
import com.mochyy.mochymusic.constants.DjVoiceModelKey
import com.mochyy.mochymusic.constants.DjVoiceOpenAiKey
import com.mochyy.mochymusic.constants.DjVoiceRegionKey
import com.mochyy.mochymusic.constants.DjVoiceStyleKey
import com.mochyy.mochymusic.constants.OpenRouterApiKey
import com.mochyy.mochymusic.playback.radio.DjVoice
import com.mochyy.mochymusic.radio.DjTalkDepth
import com.mochyy.mochymusic.radio.voice.DefaultDjIntensity
import com.mochyy.mochymusic.radio.voice.DefaultDjTalkDepth
import com.mochyy.mochymusic.radio.voice.DjSpeechSettings
import com.mochyy.mochymusic.radio.voice.DjVoiceCatalog
import com.mochyy.mochymusic.radio.voice.DjVoiceClient
import com.mochyy.mochymusic.radio.voice.DjVoiceEngine
import com.mochyy.mochymusic.radio.voice.DjVoiceOption
import com.mochyy.mochymusic.radio.voice.DjVoiceStyle
import com.mochyy.mochymusic.radio.voice.DjSpeakerPhase
import com.mochyy.mochymusic.radio.voice.resolveDjApiKey
import com.mochyy.mochymusic.ui.component.SubSettingsScaffold
import com.mochyy.mochymusic.ui.screens.audiolab.LabCard
import com.mochyy.mochymusic.ui.screens.audiolab.LabChip
import com.mochyy.mochymusic.ui.screens.audiolab.LabChips
import com.mochyy.mochymusic.ui.screens.audiolab.LabColors
import com.mochyy.mochymusic.ui.screens.audiolab.LabSectionLabel
import com.mochyy.mochymusic.ui.screens.audiolab.LabSelect
import com.mochyy.mochymusic.ui.screens.audiolab.LabSlider
import com.mochyy.mochymusic.ui.screens.audiolab.LabTextAction
import com.mochyy.mochymusic.ui.screens.audiolab.LabToggleRow
import com.mochyy.mochymusic.ui.theme.InterFontFamily
import com.mochyy.mochymusic.utils.rememberPreference
import kotlin.math.roundToInt

const val RadioVoiceSettingsRoute = "my_radio_voice"

private val WarningText = Color(0xFFFFC46B)
private val ErrorText = Color(0xFFFF8FA8)
private val SuccessText = Color(0xFF8FD98B)

@Composable
fun RadioVoiceSettingsScreen(navController: NavController) {
    val context = LocalContext.current
    val connection = LocalPlayerConnection.current
    val uriHandler = LocalUriHandler.current

    val (engineId, onEngineId) = rememberPreference(DjVoiceEngineKey, DjVoiceEngine.ANDROID.id)
    val (voiceId, onVoiceId) = rememberPreference(DjVoiceIdKey, "")
    val (model, onModel) = rememberPreference(DjVoiceModelKey, "")
    val (baseUrl, onBaseUrl) = rememberPreference(DjVoiceBaseUrlKey, "")
    val (region, onRegion) = rememberPreference(DjVoiceRegionKey, "")
    val (groupId, onGroupId) = rememberPreference(DjVoiceGroupIdKey, "")
    val (styleId, onStyleId) = rememberPreference(DjVoiceStyleKey, DjVoiceStyle.WARM.id)
    val (intensity, onIntensity) = rememberPreference(DjVoiceIntensityKey, DefaultDjIntensity)
    val (fallback, onFallback) = rememberPreference(DjVoiceFallbackKey, true)
    val (depthLevel, onDepthLevel) = rememberPreference(DjTalkDepthKey, DefaultDjTalkDepth.level)
    val (aiProvider, _) = rememberPreference(AiProviderKey, "OpenRouter")
    val (sharedKey, _) = rememberPreference(OpenRouterApiKey, "")

    // every vendor keeps its own key, so switching engines never wipes the other providers
    val openAiKeyState = rememberPreference(DjVoiceOpenAiKey, "")
    val geminiKeyState = rememberPreference(DjVoiceGeminiKey, "")
    val groqKeyState = rememberPreference(DjVoiceGroqKey, "")
    val elevenLabsKeyState = rememberPreference(DjVoiceElevenLabsKey, "")
    val miniMaxKeyState = rememberPreference(DjVoiceMiniMaxKey, "")
    val azureKeyState = rememberPreference(DjVoiceAzureKey, "")
    val customKeyState = rememberPreference(DjVoiceCustomKey, "")

    val engine = remember(engineId) { DjVoiceEngine.fromId(engineId) }
    val style = remember(styleId) { DjVoiceStyle.fromId(styleId) }
    val depth = remember(depthLevel) { DjTalkDepth.of(depthLevel) }

    val dedicatedKey = when (engine) {
        DjVoiceEngine.ANDROID -> ""
        DjVoiceEngine.OPENAI -> openAiKeyState.value
        DjVoiceEngine.GEMINI -> geminiKeyState.value
        DjVoiceEngine.GROQ -> groqKeyState.value
        DjVoiceEngine.ELEVENLABS -> elevenLabsKeyState.value
        DjVoiceEngine.MINIMAX -> miniMaxKeyState.value
        DjVoiceEngine.AZURE -> azureKeyState.value
        DjVoiceEngine.CUSTOM -> customKeyState.value
    }
    val onDedicatedKeyChange: (String) -> Unit = when (engine) {
        DjVoiceEngine.ANDROID -> { _: String -> }
        DjVoiceEngine.OPENAI -> { value: String -> openAiKeyState.value = value }
        DjVoiceEngine.GEMINI -> { value: String -> geminiKeyState.value = value }
        DjVoiceEngine.GROQ -> { value: String -> groqKeyState.value = value }
        DjVoiceEngine.ELEVENLABS -> { value: String -> elevenLabsKeyState.value = value }
        DjVoiceEngine.MINIMAX -> { value: String -> miniMaxKeyState.value = value }
        DjVoiceEngine.AZURE -> { value: String -> azureKeyState.value = value }
        DjVoiceEngine.CUSTOM -> { value: String -> customKeyState.value = value }
    }

    val apiKey = remember(engine, dedicatedKey, aiProvider, sharedKey) {
        resolveDjApiKey(engine, dedicatedKey, aiProvider, sharedKey)
    }
    val settings = remember(
        engine, voiceId, model, apiKey, baseUrl, region, groupId, style, intensity, fallback,
    ) {
        DjSpeechSettings(
            engine = engine,
            voiceId = voiceId,
            model = model,
            apiKey = apiKey,
            baseUrl = baseUrl,
            region = region,
            groupId = groupId,
            style = style,
            intensity = intensity,
            fallbackToSystem = fallback,
        )
    }
    val problem = djVoiceProblem(settings)

    val previewing by collectFlowState(connection?.djPreviewing, false)
    val djPhase by collectFlowState(connection?.djPhase, DjSpeakerPhase.IDLE)
    val activeVoice by collectFlowState<String?>(connection?.djActiveVoice, null)
    val voiceError by collectFlowState<String?>(connection?.djVoiceError, null)
    val androidStatus by collectFlowState(connection?.djVoiceStatus, DjVoice.Status.IDLE)

    // leaving the studio must not leave a sample holding the music down, but an on-air line keeps playing
    val previewingNow by rememberUpdatedState(previewing)
    DisposableEffect(connection) {
        onDispose { if (previewingNow) connection?.stopDjVoice() }
    }

    val voiceClient = remember { DjVoiceClient() }
    var fetchNonce by remember { mutableIntStateOf(0) }
    var fetching by remember { mutableStateOf(false) }
    var fetchedVoices by remember { mutableStateOf<List<DjVoiceOption>?>(null) }
    var fetchedCount by remember { mutableStateOf<Int?>(null) }
    var fetchError by remember { mutableStateOf<String?>(null) }
    var fetchEmpty by remember { mutableStateOf(false) }

    LaunchedEffect(engine, fetchNonce) {
        if (fetchNonce == 0 || !engine.canFetchVoices) return@LaunchedEffect
        fetching = true
        fetchError = null
        fetchEmpty = false
        val result = voiceClient.fetchVoices(engine, settings.apiKey, settings.region)
        fetching = false
        result.onSuccess { voices ->
            if (voices.isEmpty()) {
                fetchedVoices = null
                fetchedCount = null
                fetchEmpty = true
            } else {
                fetchedVoices = voices
                fetchedCount = voices.size
                fetchEmpty = false
            }
        }.onFailure { error ->
            fetchError = error.message?.takeIf { it.isNotBlank() }
                ?: error::class.simpleName
                ?: "unknown error"
        }
    }

    fun selectEngine(next: DjVoiceEngine) {
        if (next == engine) return
        connection?.stopDjVoice()
        onEngineId(next.id)
        // voice, model and endpoint belong to the previous engine; start the new one at its defaults
        onVoiceId("")
        onModel("")
        onBaseUrl("")
        onRegion("")
        onGroupId("")
        fetchedVoices = null
        fetchedCount = null
        fetchError = null
        fetchEmpty = false
        fetching = false
        fetchNonce = 0
    }

    val engineLabels = DjVoiceEngine.entries.map { it.label }
    val styleChips = ArrayList<LabChip>(DjVoiceStyle.entries.size)
    for (option in DjVoiceStyle.entries) {
        styleChips += LabChip(option.id, stringResource(option.labelRes()))
    }
    val depthAccounts = DjTalkDepth.entries
    val depthLabels = ArrayList<String>(depthAccounts.size)
    for (option in depthAccounts) {
        depthLabels += stringResource(option.labelRes())
    }

    SubSettingsScaffold(
        title = stringResource(R.string.myradio_voice_title),
        backLabel = stringResource(R.string.myradio_voice_back),
        onBack = { navController.navigateUp() },
    ) {
        Text(
            text = stringResource(R.string.myradio_voice_intro),
            color = LabColors.Secondary,
            fontFamily = InterFontFamily,
            fontSize = 13.sp,
            lineHeight = 18.sp,
            modifier = Modifier.padding(start = 4.dp, end = 4.dp, bottom = 8.dp),
        )

        LabSectionLabel(text = stringResource(R.string.myradio_voice_engine_section))
        LabSelect(
            options = engineLabels,
            selectedIndex = engine.ordinal,
            onSelect = { index ->
                DjVoiceEngine.entries.getOrNull(index)?.let(::selectEngine)
            },
            contentDescription = stringResource(R.string.myradio_voice_engine_section),
            mutedIndex = -1,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(engineNoteRes(engine)),
            color = LabColors.Secondary,
            fontFamily = InterFontFamily,
            fontSize = 12.sp,
            lineHeight = 17.sp,
            modifier = Modifier.padding(horizontal = 4.dp),
        )

        if (engine != DjVoiceEngine.ANDROID) {
            Spacer(Modifier.height(16.dp))
            LabSectionLabel(text = stringResource(R.string.myradio_voice_connection_section))
            LabCard(padding = 14.dp) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (engine.needsKey) {
                        OutlinedTextField(
                            value = dedicatedKey,
                            onValueChange = { onDedicatedKeyChange(it.trim()) },
                            label = { Text(stringResource(R.string.myradio_voice_key_label)) },
                            placeholder = {
                                val hint = engine.keyHint
                                if (hint != null) Text(hint)
                            },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                val keyStatus = when {
                                    dedicatedKey.isNotBlank() ->
                                        stringResource(R.string.myradio_voice_key_saved, engine.label)
                                    apiKey.isNotBlank() ->
                                        stringResource(R.string.myradio_voice_key_shared, engine.aiProviderId ?: engine.label)
                                    else -> stringResource(R.string.myradio_voice_key_missing)
                                }
                                Text(
                                    text = keyStatus,
                                    color = if (apiKey.isBlank()) WarningText else LabColors.Secondary,
                                    fontFamily = InterFontFamily,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 12.sp,
                                )
                                if (engine.aiProviderId != null) {
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        text = stringResource(R.string.myradio_voice_shared_hint),
                                        color = LabColors.Faint,
                                        fontFamily = InterFontFamily,
                                        fontSize = 10.5.sp,
                                        lineHeight = 14.sp,
                                    )
                                }
                            }
                            val page = engine.keyPage
                            if (page != null) {
                                Spacer(Modifier.width(6.dp))
                                LabTextAction(
                                    text = stringResource(R.string.myradio_voice_get_key),
                                    onClick = { runCatching { uriHandler.openUri(page) } },
                                )
                            }
                        }
                    }

                    if (engine.needsRegion) {
                        OutlinedTextField(
                            value = region,
                            onValueChange = { onRegion(it.trim()) },
                            label = { Text(stringResource(R.string.myradio_voice_region_label)) },
                            placeholder = { Text(stringResource(R.string.myradio_voice_region_hint)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    if (engine == DjVoiceEngine.OPENAI || engine == DjVoiceEngine.GROQ || engine == DjVoiceEngine.CUSTOM) {
                        OutlinedTextField(
                            value = baseUrl,
                            onValueChange = { onBaseUrl(it.trim()) },
                            label = {
                                Text(
                                    stringResource(
                                        if (engine.needsBaseUrl) R.string.myradio_voice_base_url_required
                                        else R.string.myradio_voice_base_url_optional,
                                    ),
                                )
                            },
                            placeholder = { Text(stringResource(R.string.myradio_voice_base_url_hint)) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    if (engine != DjVoiceEngine.AZURE) {
                        OutlinedTextField(
                            value = model,
                            onValueChange = { onModel(it.trim()) },
                            label = { Text(stringResource(R.string.myradio_voice_model_label)) },
                            placeholder = {
                                if (engine.defaultModel.isNotBlank()) Text(engine.defaultModel)
                            },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    if (engine == DjVoiceEngine.MINIMAX) {
                        OutlinedTextField(
                            value = groupId,
                            onValueChange = { onGroupId(it.trim()) },
                            label = { Text(stringResource(R.string.myradio_voice_group_id_label)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    Text(
                        text = stringResource(R.string.myradio_voice_keys_encrypted),
                        color = LabColors.Faint,
                        fontFamily = InterFontFamily,
                        fontSize = 10.5.sp,
                        lineHeight = 14.sp,
                    )
                }
            }
        }

        Spacer(Modifier.height(16.dp))
        LabSectionLabel(text = stringResource(R.string.myradio_voice_voice_section))
        LabCard(padding = 14.dp) {
            if (engine == DjVoiceEngine.ANDROID) {
                val statusLabel = stringResource(
                    when (androidStatus) {
                        DjVoice.Status.IDLE -> R.string.myradio_voice_android_idle
                        DjVoice.Status.PREPARING -> R.string.myradio_voice_android_preparing
                        DjVoice.Status.READY -> R.string.myradio_voice_android_ready
                        DjVoice.Status.UNAVAILABLE -> R.string.myradio_voice_android_unavailable
                    },
                )
                Text(
                    text = stringResource(R.string.myradio_voice_android_status, statusLabel),
                    color = if (androidStatus == DjVoice.Status.UNAVAILABLE) WarningText else LabColors.Secondary,
                    fontFamily = InterFontFamily,
                    fontSize = 12.5.sp,
                    lineHeight = 17.sp,
                )
                Spacer(Modifier.height(8.dp))
                LabTextAction(
                    text = stringResource(R.string.myradio_voice_open_tts),
                    onClick = { openSystemTtsSettings(context) },
                )
            } else {
                val baseVoices = fetchedVoices ?: DjVoiceCatalog.forEngine(engine)
                val currentVoice = settings.resolvedVoiceId
                val voices = remember(baseVoices, currentVoice) {
                    if (currentVoice.isBlank() || baseVoices.any { it.id == currentVoice }) {
                        baseVoices
                    } else {
                        listOf(
                            DjVoiceOption(
                                id = currentVoice,
                                label = currentVoice,
                                description = "Custom",
                            ),
                        ) + baseVoices
                    }
                }
                if (voices.isNotEmpty()) {
                    val voiceLabels = voices.map { voiceOptionLine(it) }
                    val selectedVoice = voices.indexOfFirst { it.id == currentVoice }.coerceAtLeast(0)
                    Text(
                        text = stringResource(R.string.myradio_voice_pick_voice),
                        color = LabColors.Secondary,
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 12.sp,
                    )
                    Spacer(Modifier.height(6.dp))
                    LabSelect(
                        options = voiceLabels,
                        selectedIndex = selectedVoice,
                        onSelect = { index -> voices.getOrNull(index)?.let { onVoiceId(it.id) } },
                        contentDescription = stringResource(R.string.myradio_voice_pick_voice),
                        mutedIndex = -1,
                        maxListHeight = 280.dp,
                    )
                    Spacer(Modifier.height(12.dp))
                }

                OutlinedTextField(
                    value = voiceId,
                    onValueChange = { onVoiceId(it.trim()) },
                    label = { Text(stringResource(R.string.myradio_voice_custom_voice_label)) },
                    placeholder = {
                        if (engine.defaultVoice.isNotBlank()) {
                            Text(stringResource(R.string.myradio_voice_custom_voice_placeholder, engine.defaultVoice))
                        } else {
                            Text(stringResource(R.string.myradio_voice_custom_voice_example))
                        }
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.myradio_voice_custom_voice_hint),
                    color = LabColors.Faint,
                    fontFamily = InterFontFamily,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                )

                if (engine.canFetchVoices) {
                    Spacer(Modifier.height(10.dp))
                    LabTextAction(
                        text = stringResource(
                            if (fetching) R.string.myradio_voice_fetching else R.string.myradio_voice_fetch,
                        ),
                        enabled = !fetching,
                        busy = fetching,
                        onClick = { fetchNonce++ },
                    )
                    fetchedCount?.let { count ->
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.myradio_voice_fetched, count),
                            color = SuccessText,
                            fontFamily = InterFontFamily,
                            fontSize = 11.5.sp,
                        )
                    }
                    if (fetchEmpty) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.myradio_voice_fetch_empty),
                            color = WarningText,
                            fontFamily = InterFontFamily,
                            fontSize = 11.5.sp,
                        )
                    }
                    fetchError?.let { error ->
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.myradio_voice_fetch_failed, error),
                            color = ErrorText,
                            fontFamily = InterFontFamily,
                            fontSize = 11.5.sp,
                            lineHeight = 15.sp,
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(16.dp))
        LabSectionLabel(text = stringResource(R.string.myradio_voice_style_section))
        LabCard(padding = 14.dp) {
            LabChips(
                chips = styleChips,
                selectedKey = style.id,
                onSelect = { id -> onStyleId(id) },
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(style.summaryRes()),
                color = LabColors.Primary,
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = 13.sp,
            )
            Spacer(Modifier.height(8.dp))
            LabSlider(
                label = stringResource(R.string.myradio_voice_intensity),
                valueText = "$intensity%",
                value = intensity.toFloat(),
                onValueChange = { onIntensity(it.roundToInt().coerceIn(0, 100)) },
                valueRange = 0f..100f,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = stringResource(
                    if (engine == DjVoiceEngine.ANDROID) R.string.myradio_voice_style_note_android
                    else R.string.myradio_voice_style_note_remote,
                ),
                color = LabColors.Faint,
                fontFamily = InterFontFamily,
                fontSize = 11.sp,
                lineHeight = 15.sp,
            )
        }

        Spacer(Modifier.height(16.dp))
        LabSectionLabel(text = stringResource(R.string.myradio_voice_depth_section))
        LabCard(padding = 14.dp) {
            LabSelect(
                options = depthLabels,
                selectedIndex = depthAccounts.indexOf(depth).coerceAtLeast(0),
                onSelect = { index ->
                    depthAccounts.getOrNull(index)?.let { onDepthLevel(it.level) }
                },
                contentDescription = stringResource(R.string.myradio_voice_depth_section),
                mutedIndex = -1,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(depth.summaryRes()),
                color = LabColors.Primary,
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = 13.sp,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.myradio_voice_depth_note),
                color = LabColors.Faint,
                fontFamily = InterFontFamily,
                fontSize = 11.sp,
                lineHeight = 15.sp,
            )
        }

        if (engine != DjVoiceEngine.ANDROID) {
            Spacer(Modifier.height(10.dp))
            LabCard(padding = 10.dp) {
                LabToggleRow(
                    title = stringResource(R.string.myradio_voice_fallback_title),
                    subtitle = stringResource(R.string.myradio_voice_fallback_sub),
                    checked = fallback,
                    onCheckedChange = { onFallback(it) },
                )
            }
        }

        Spacer(Modifier.height(16.dp))
        LabSectionLabel(text = stringResource(R.string.myradio_voice_preview_section))
        LabCard(padding = 14.dp) {
            Text(
                text = stringResource(R.string.myradio_voice_preview_ready, settings.displayLabel()),
                color = LabColors.Primary,
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = 13.sp,
            )
            if (problem != null) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = problem,
                    color = WarningText,
                    fontFamily = InterFontFamily,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                )
            }
            if (previewing) {
                Spacer(Modifier.height(6.dp))
                val shownVoice = activeVoice ?: settings.displayLabel()
                Text(
                    text = stringResource(
                        if (djPhase == DjSpeakerPhase.SYNTHESIZING) R.string.myradio_voice_preview_preparing
                        else R.string.myradio_voice_previewing,
                        shownVoice,
                    ),
                    color = LabColors.Secondary,
                    fontFamily = InterFontFamily,
                    fontSize = 12.sp,
                )
            }
            voiceError?.let { error ->
                Spacer(Modifier.height(6.dp))
                Text(
                    text = stringResource(R.string.myradio_voice_preview_error, error),
                    color = ErrorText,
                    fontFamily = InterFontFamily,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                )
            }
            Spacer(Modifier.height(10.dp))
            val canTap = previewing || (connection != null && problem == null)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(
                        when {
                            !canTap -> Color.White.copy(alpha = 0.07f)
                            previewing -> Color(0xFF34343A)
                            else -> Color.White
                        },
                    )
                    .clickable(enabled = canTap) {
                        if (previewing) {
                            connection?.stopDjVoice()
                        } else {
                            connection?.previewDjVoice(settings)
                        }
                    }
                    .padding(vertical = 13.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stringResource(
                        if (previewing) R.string.myradio_voice_preview_stop
                        else R.string.myradio_voice_preview_button,
                    ),
                    color = when {
                        !canTap -> LabColors.Faint
                        previewing -> Color.White
                        else -> Color.Black
                    },
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp,
                )
            }
        }
        Spacer(Modifier.height(12.dp))
    }
}

private fun engineNoteRes(engine: DjVoiceEngine): Int = when (engine) {
    DjVoiceEngine.ANDROID -> R.string.myradio_voice_engine_android
    DjVoiceEngine.OPENAI -> R.string.myradio_voice_engine_openai
    DjVoiceEngine.GEMINI -> R.string.myradio_voice_engine_gemini
    DjVoiceEngine.GROQ -> R.string.myradio_voice_engine_groq
    DjVoiceEngine.ELEVENLABS -> R.string.myradio_voice_engine_elevenlabs
    DjVoiceEngine.MINIMAX -> R.string.myradio_voice_engine_minimax
    DjVoiceEngine.AZURE -> R.string.myradio_voice_engine_azure
    DjVoiceEngine.CUSTOM -> R.string.myradio_voice_engine_custom
}

private fun voiceOptionLine(option: DjVoiceOption): String {
    val extras = listOf(option.gender, option.description).filter { it.isNotBlank() }
    return if (extras.isEmpty()) option.label else "${option.label} · ${extras.joinToString(" · ")}"
}
