// shared compose glue for the radio voice studio: settings snapshot, localized style/depth names,
// flow collection with a nullable connection, and the Android TTS settings shortcut

package com.mochyy.mochymusic.ui.screens.radio

import android.content.Context
import android.content.Intent
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.mochyy.mochymusic.R
import com.mochyy.mochymusic.radio.DjTalkDepth
import com.mochyy.mochymusic.radio.voice.DjRadioSettings
import com.mochyy.mochymusic.radio.voice.DjSpeechSettings
import com.mochyy.mochymusic.radio.voice.DjVoiceStyle
import com.mochyy.mochymusic.radio.voice.readDjRadioSettings
import com.mochyy.mochymusic.utils.PreferencesCache
import com.mochyy.mochymusic.utils.dataStore
import kotlinx.coroutines.flow.StateFlow

/** Reads the sealed settings store once and recomposes when any preference changes. */
@Composable
fun rememberDjRadioSettings(): DjRadioSettings {
    val store = LocalContext.current.applicationContext.dataStore
    PreferencesCache.current(store)
    val prefs = PreferencesCache.snapshot.value
    return remember(prefs) { readDjRadioSettings(prefs) }
}

/** Collects a flow that may be absent when the player service is not bound yet. */
@Composable
fun <T> collectFlowState(flow: StateFlow<T>?, initial: T): State<T> =
    produceState(initial, flow) {
        flow?.collect { value = it }
    }

/** Opens the phone's system text-to-speech settings, the same place the station notice uses. */
fun openSystemTtsSettings(context: Context) {
    val intent = Intent("com.android.settings.TTS_SETTINGS")
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(intent) }
}

/** Localized explanation of what still has to be filled in before the voice can speak. */
@Composable
fun djVoiceProblem(settings: DjSpeechSettings): String? {
    val engine = settings.engine
    return when {
        engine == com.mochyy.mochymusic.radio.voice.DjVoiceEngine.ANDROID -> null
        engine.needsKey && settings.apiKey.isBlank() ->
            stringResource(R.string.myradio_voice_missing_key, engine.label)
        engine.needsRegion && settings.region.isBlank() ->
            stringResource(R.string.myradio_voice_missing_region)
        engine.needsBaseUrl && settings.baseUrl.isBlank() ->
            stringResource(R.string.myradio_voice_missing_endpoint)
        engine == com.mochyy.mochymusic.radio.voice.DjVoiceEngine.CUSTOM && settings.resolvedVoiceId.isBlank() ->
            stringResource(R.string.myradio_voice_missing_voice)
        engine == com.mochyy.mochymusic.radio.voice.DjVoiceEngine.AZURE && settings.resolvedVoiceId.isBlank() ->
            stringResource(R.string.myradio_voice_missing_voice)
        engine != com.mochyy.mochymusic.radio.voice.DjVoiceEngine.AZURE && settings.resolvedModel.isBlank() ->
            stringResource(R.string.myradio_voice_missing_model)
        else -> null
    }
}

@StringRes
fun DjVoiceStyle.labelRes(): Int = when (this) {
    DjVoiceStyle.WARM -> R.string.myradio_voice_style_warm_label
    DjVoiceStyle.ENERGETIC -> R.string.myradio_voice_style_energetic_label
    DjVoiceStyle.NIGHT -> R.string.myradio_voice_style_night_label
    DjVoiceStyle.STORY -> R.string.myradio_voice_style_story_label
    DjVoiceStyle.PLAYFUL -> R.string.myradio_voice_style_playful_label
    DjVoiceStyle.CINEMATIC -> R.string.myradio_voice_style_cinematic_label
    DjVoiceStyle.TENDER -> R.string.myradio_voice_style_tender_label
    DjVoiceStyle.PASSIONATE -> R.string.myradio_voice_style_passionate_label
}

@StringRes
fun DjVoiceStyle.summaryRes(): Int = when (this) {
    DjVoiceStyle.WARM -> R.string.myradio_voice_style_warm_summary
    DjVoiceStyle.ENERGETIC -> R.string.myradio_voice_style_energetic_summary
    DjVoiceStyle.NIGHT -> R.string.myradio_voice_style_night_summary
    DjVoiceStyle.STORY -> R.string.myradio_voice_style_story_summary
    DjVoiceStyle.PLAYFUL -> R.string.myradio_voice_style_playful_summary
    DjVoiceStyle.CINEMATIC -> R.string.myradio_voice_style_cinematic_summary
    DjVoiceStyle.TENDER -> R.string.myradio_voice_style_tender_summary
    DjVoiceStyle.PASSIONATE -> R.string.myradio_voice_style_passionate_summary
}

@StringRes
fun DjTalkDepth.labelRes(): Int = when (this) {
    DjTalkDepth.INTRO -> R.string.myradio_voice_depth_intro_label
    DjTalkDepth.BOOKENDS -> R.string.myradio_voice_depth_bookends_label
    DjTalkDepth.MIDDLE -> R.string.myradio_voice_depth_middle_label
    DjTalkDepth.THROUGHOUT -> R.string.myradio_voice_depth_throughout_label
}

@StringRes
fun DjTalkDepth.summaryRes(): Int = when (this) {
    DjTalkDepth.INTRO -> R.string.myradio_voice_depth_intro_summary
    DjTalkDepth.BOOKENDS -> R.string.myradio_voice_depth_bookends_summary
    DjTalkDepth.MIDDLE -> R.string.myradio_voice_depth_middle_summary
    DjTalkDepth.THROUGHOUT -> R.string.myradio_voice_depth_throughout_summary
}
