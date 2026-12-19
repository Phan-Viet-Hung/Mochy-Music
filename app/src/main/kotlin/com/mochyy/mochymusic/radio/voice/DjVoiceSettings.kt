// bridges the encrypted settings store to the dj's voice model and keeps the per-engine API keys apart
// from the shared AI key while still letting the same vendor reuse it when nothing dedicated is set

package com.mochyy.mochymusic.radio.voice

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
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
import com.mochyy.mochymusic.radio.DjTalkDepth
import com.mochyy.mochymusic.utils.PreferencesCache

data class DjRadioSettings(
    val voice: DjSpeechSettings,
    val depth: DjTalkDepth,
)

fun DjVoiceEngine.secretKey(): Preferences.Key<String>? = when (this) {
    DjVoiceEngine.ANDROID -> null
    DjVoiceEngine.OPENAI -> DjVoiceOpenAiKey
    DjVoiceEngine.GEMINI -> DjVoiceGeminiKey
    DjVoiceEngine.GROQ -> DjVoiceGroqKey
    DjVoiceEngine.ELEVENLABS -> DjVoiceElevenLabsKey
    DjVoiceEngine.MINIMAX -> DjVoiceMiniMaxKey
    DjVoiceEngine.AZURE -> DjVoiceAzureKey
    DjVoiceEngine.CUSTOM -> DjVoiceCustomKey
}

/** The dedicated key wins; otherwise the shared AI key is used only when it belongs to the same vendor. */
fun resolveDjApiKey(
    engine: DjVoiceEngine,
    dedicatedKey: String,
    aiProvider: String,
    aiKey: String,
): String {
    val own = dedicatedKey.trim()
    if (own.isNotBlank()) return own
    val vendor = engine.aiProviderId ?: return ""
    return if (aiProvider == vendor) aiKey.trim() else ""
}

fun readDjRadioSettings(prefs: Preferences): DjRadioSettings {
    val engine = DjVoiceEngine.fromId(prefs[DjVoiceEngineKey])
    val dedicated = engine.secretKey()?.let { prefs[it] }.orEmpty()
    val apiKey = resolveDjApiKey(
        engine = engine,
        dedicatedKey = dedicated,
        aiProvider = prefs[AiProviderKey].orEmpty(),
        aiKey = prefs[OpenRouterApiKey].orEmpty(),
    )
    return DjRadioSettings(
        voice = DjSpeechSettings(
            engine = engine,
            voiceId = prefs[DjVoiceIdKey].orEmpty(),
            model = prefs[DjVoiceModelKey].orEmpty(),
            apiKey = apiKey,
            baseUrl = prefs[DjVoiceBaseUrlKey].orEmpty(),
            region = prefs[DjVoiceRegionKey].orEmpty(),
            groupId = prefs[DjVoiceGroupIdKey].orEmpty(),
            style = DjVoiceStyle.fromId(prefs[DjVoiceStyleKey]),
            intensity = (prefs[DjVoiceIntensityKey] ?: DefaultDjIntensity).coerceIn(0, 100),
            fallbackToSystem = prefs[DjVoiceFallbackKey] ?: true,
        ),
        depth = DjTalkDepth.of(prefs[DjTalkDepthKey] ?: DefaultDjTalkDepth.level),
    )
}

fun readDjRadioSettings(store: DataStore<Preferences>): DjRadioSettings =
    readDjRadioSettings(PreferencesCache.current(store))

const val DefaultDjIntensity = 70
val DefaultDjTalkDepth: DjTalkDepth = DjTalkDepth.THROUGHOUT
