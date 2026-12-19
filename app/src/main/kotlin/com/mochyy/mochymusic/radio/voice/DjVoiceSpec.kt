// the radio's voice studio: engines, their built-in voices, emotional reading styles and the
// small pure helpers that turn a style into prompt / pitch / rate / emotion settings

package com.mochyy.mochymusic.radio.voice

import kotlin.math.roundToInt

enum class DjVoiceEngine(
    val id: String,
    val label: String,
    val defaultModel: String,
    val defaultVoice: String,
    val keyPage: String? = null,
    val keyHint: String? = null,
    val needsKey: Boolean = true,
    val needsRegion: Boolean = false,
    val needsBaseUrl: Boolean = false,
    val supportsStyle: Boolean = false,
    val canFetchVoices: Boolean = false,
    /** matches TranslationProvider.id, so the existing AI key can be reused for the same vendor */
    val aiProviderId: String? = null,
    val audioFormat: String = "mp3",
    val note: String = "",
) {
    ANDROID(
        id = "android",
        label = "Android TTS",
        defaultModel = "",
        defaultVoice = "",
        needsKey = false,
        note = "system",
    ),
    OPENAI(
        id = "openai",
        label = "OpenAI",
        defaultModel = "gpt-4o-mini-tts",
        defaultVoice = "coral",
        keyPage = "https://platform.openai.com/api-keys",
        keyHint = "sk-...",
        supportsStyle = true,
        aiProviderId = "OpenAI",
    ),
    GEMINI(
        id = "gemini",
        label = "Google Gemini",
        defaultModel = "gemini-2.5-flash-preview-tts",
        defaultVoice = "Kore",
        keyPage = "https://aistudio.google.com/apikey",
        keyHint = "AIza...",
        supportsStyle = true,
        aiProviderId = "Gemini",
    ),
    GROQ(
        id = "groq",
        label = "Groq PlayAI",
        defaultModel = "playai-tts",
        defaultVoice = "Fritz-PlayAI",
        keyPage = "https://console.groq.com/keys",
        keyHint = "gsk_...",
        aiProviderId = "Groq",
        audioFormat = "wav",
        note = "groq",
    ),
    ELEVENLABS(
        id = "elevenlabs",
        label = "ElevenLabs",
        defaultModel = "eleven_multilingual_v2",
        defaultVoice = "21m00Tcm4TlvDq8ikWAM",
        keyPage = "https://elevenlabs.io/app/settings/api-keys",
        keyHint = "sk_...",
        supportsStyle = true,
        canFetchVoices = true,
    ),
    MINIMAX(
        id = "minimax",
        label = "MiniMax",
        defaultModel = "speech-2.5-hd-preview",
        defaultVoice = "Wise_Woman",
        keyPage = "https://platform.minimax.io/user-center/basic-information/interface-key",
        supportsStyle = true,
    ),
    AZURE(
        id = "azure",
        label = "Azure Speech",
        defaultModel = "",
        defaultVoice = "vi-VN-HoaiMyNeural",
        keyPage = "https://portal.azure.com/#create/Microsoft.CognitiveServicesSpeechServices",
        keyHint = "Azure Speech key",
        needsRegion = true,
        supportsStyle = true,
        canFetchVoices = true,
        note = "azure",
    ),
    CUSTOM(
        id = "custom",
        label = "Custom endpoint",
        defaultModel = "tts-1",
        defaultVoice = "",
        needsKey = false,
        needsBaseUrl = true,
        supportsStyle = true,
        note = "custom",
    ),
    ;

    companion object {
        fun fromId(id: String?): DjVoiceEngine = entries.firstOrNull { it.id == id } ?: ANDROID
    }
}

data class DjVoiceOption(
    val id: String,
    val label: String,
    val language: String = "",
    val gender: String = "",
    val description: String = "",
)

enum class DjVoiceStyle(
    val id: String,
    val label: String,
    val summary: String,
    val prompt: String,
    val pitch: Float,
    val rate: Float,
    val elevenStability: Float,
    val elevenStyle: Float,
    val minimaxEmotion: String,
    val azureStyle: String?,
) {
    WARM(
        id = "warm",
        label = "Đầm ấm",
        summary = "Trầm, gần gũi, chậm rãi",
        prompt = "Giọng kể chuyện trầm ấm, gần gũi, chậm rãi, có chiều sâu cảm xúc, như đang tâm sự bên tai.",
        pitch = 0.94f,
        rate = 0.92f,
        elevenStability = 0.62f,
        elevenStyle = 0.42f,
        minimaxEmotion = "neutral",
        azureStyle = "calm",
    ),
    ENERGETIC(
        id = "energetic",
        label = "Sôi động",
        summary = "MC, hào hứng, bốc lửa",
        prompt = "Giọng MC đầy năng lượng, hào hứng, bốc lửa, nhịp nhanh, cuốn theo nhịp nhạc.",
        pitch = 1.08f,
        rate = 1.08f,
        elevenStability = 0.38f,
        elevenStyle = 0.86f,
        minimaxEmotion = "happy",
        azureStyle = "cheerful",
    ),
    NIGHT(
        id = "night",
        label = "Đêm khuya",
        summary = "Thì thầm, chậm, tối",
        prompt = "Giọng đêm khuya thì thầm, chậm rãi, trầm, gần như đang nói bên tai.",
        pitch = 0.88f,
        rate = 0.86f,
        elevenStability = 0.74f,
        elevenStyle = 0.26f,
        minimaxEmotion = "neutral",
        azureStyle = "whispering",
    ),
    STORY(
        id = "story",
        label = "Kể chuyện",
        summary = "Ấm, có nhịp kể",
        prompt = "Giọng kể chuyện có nhịp điệu, ấm áp, dẫn dắt cảm xúc theo từng câu.",
        pitch = 0.97f,
        rate = 0.95f,
        elevenStability = 0.64f,
        elevenStyle = 0.4f,
        minimaxEmotion = "neutral",
        azureStyle = "calm",
    ),
    PLAYFUL(
        id = "playful",
        label = "Tinh nghịch",
        summary = "Vui, lém lỉnh",
        prompt = "Giọng vui vẻ, tinh nghịch, lém lỉnh, có nụ cười trong câu.",
        pitch = 1.04f,
        rate = 1.03f,
        elevenStability = 0.35f,
        elevenStyle = 0.8f,
        minimaxEmotion = "happy",
        azureStyle = "cheerful",
    ),
    CINEMATIC(
        id = "cinematic",
        label = "Điện ảnh",
        summary = "Trầm hùng, kịch tính",
        prompt = "Giọng điện ảnh trầm hùng, kịch tính, chậm và có uy lực.",
        pitch = 0.92f,
        rate = 0.9f,
        elevenStability = 0.72f,
        elevenStyle = 0.56f,
        minimaxEmotion = "neutral",
        azureStyle = "newscast",
    ),
    TENDER(
        id = "tender",
        label = "Dịu dàng",
        summary = "Nhẹ, mềm, tình cảm",
        prompt = "Giọng dịu dàng, mềm mại, tình cảm, như đang tâm sự với người thân.",
        pitch = 0.98f,
        rate = 0.92f,
        elevenStability = 0.66f,
        elevenStyle = 0.44f,
        minimaxEmotion = "neutral",
        azureStyle = "gentle",
    ),
    PASSIONATE(
        id = "passionate",
        label = "Nồng nhiệt",
        summary = "Mãnh liệt, say đắm",
        prompt = "Giọng nồng nhiệt, say đắm, mãnh liệt, truyền cảm hứng.",
        pitch = 1.03f,
        rate = 1.02f,
        elevenStability = 0.42f,
        elevenStyle = 0.76f,
        minimaxEmotion = "happy",
        azureStyle = "excited",
    ),
    ;

    companion object {
        fun fromId(id: String?): DjVoiceStyle = entries.firstOrNull { it.id == id } ?: WARM
    }
}

object DjVoiceCatalog {
    private val openAi = listOf(
        DjVoiceOption("alloy", "Alloy", "Đa ngôn ngữ", "Trung tính", "Cân bằng, rõ ràng"),
        DjVoiceOption("ash", "Ash", "Đa ngôn ngữ", "Nam", "Trầm, điềm tĩnh"),
        DjVoiceOption("ballad", "Ballad", "Đa ngôn ngữ", "Nam", "Ấm, giàu cảm xúc"),
        DjVoiceOption("coral", "Coral", "Đa ngôn ngữ", "Nữ", "Ấm, tự nhiên"),
        DjVoiceOption("echo", "Echo", "Đa ngôn ngữ", "Nam", "Rõ, chắc"),
        DjVoiceOption("fable", "Fable", "Đa ngôn ngữ", "Nam", "Kể chuyện, Anh"),
        DjVoiceOption("nova", "Nova", "Đa ngôn ngữ", "Nữ", "Sáng, tươi"),
        DjVoiceOption("onyx", "Onyx", "Đa ngôn ngữ", "Nam", "Trầm, dày"),
        DjVoiceOption("sage", "Sage", "Đa ngôn ngữ", "Nữ", "Điềm tĩnh, dịu"),
        DjVoiceOption("shimmer", "Shimmer", "Đa ngôn ngữ", "Nữ", "Mềm, nhẹ"),
        DjVoiceOption("verse", "Verse", "Đa ngôn ngữ", "Nam", "Biểu cảm"),
    )

    private val gemini = listOf(
        "Zephyr", "Puck", "Charon", "Kore", "Fenrir", "Leda", "Orus", "Aoede",
        "Callirrhoe", "Autonoe", "Enceladus", "Iapetus", "Umbriel", "Algieba",
        "Despina", "Erinome", "Algenib", "Rasalgethi", "Laomedeia", "Achernar",
        "Alnilam", "Schedar", "Gacrux", "Pulcherrima", "Achird", "Zubenelgenubi",
        "Vindemiatrix", "Sadachbia", "Sadaltager", "Sulafat",
    ).map { name -> DjVoiceOption(name, name, "Đa ngôn ngữ", "", "Giọng Gemini") }

    private val groq = listOf(
        "Arista-PlayAI", "Atlas-PlayAI", "Basil-PlayAI", "Briggs-PlayAI", "Calypso-PlayAI",
        "Celeste-PlayAI", "Cheyenne-PlayAI", "Chip-PlayAI", "Cillian-PlayAI", "Deedee-PlayAI",
        "Fritz-PlayAI", "Gail-PlayAI", "Indigo-PlayAI", "Mamaw-PlayAI", "Mason-PlayAI",
        "Mikail-PlayAI", "Mitch-PlayAI", "Nia-PlayAI", "Quinn-PlayAI", "Ruby-PlayAI",
        "Thunder-PlayAI",
    ).map { name -> DjVoiceOption(name, name, "Tiếng Anh", "", "PlayAI") }

    private val elevenFallback = listOf(
        DjVoiceOption("21m00Tcm4TlvDq8ikWAM", "Rachel", "Đa ngôn ngữ", "Nữ", "Ấm, tự nhiên"),
        DjVoiceOption("pNInz6obpgDQGcFmaJgB", "Adam", "Đa ngôn ngữ", "Nam", "Trầm, chắc"),
        DjVoiceOption("EXAVITQu4vr4xnSDxMaL", "Sarah", "Đa ngôn ngữ", "Nữ", "Nhẹ, rõ"),
        DjVoiceOption("hpp4J3VqNfWAUOO0d1Us", "Bella", "Đa ngôn ngữ", "Nữ", "Mềm, biểu cảm"),
        DjVoiceOption("AZnzlk1XvdvUeBnXmlld", "Domi", "Đa ngôn ngữ", "Nữ", "Mạnh, rõ"),
    )

    private val miniMax = listOf(
        DjVoiceOption("Wise_Woman", "Wise Woman", "Tiếng Việt", "Nữ", "Chín chắn, ấm"),
        DjVoiceOption("Calm_Woman", "Calm Woman", "Tiếng Việt", "Nữ", "Điềm tĩnh"),
        DjVoiceOption("Lively_Girl", "Lively Girl", "Tiếng Việt", "Nữ", "Tươi vui"),
        DjVoiceOption("Lovely_Girl", "Lovely Girl", "Tiếng Việt", "Nữ", "Dễ thương"),
        DjVoiceOption("Sweet_Girl_2", "Sweet Girl", "Tiếng Việt", "Nữ", "Ngọt ngào"),
        DjVoiceOption("Exuberant_Girl", "Exuberant Girl", "Tiếng Việt", "Nữ", "Hào hứng"),
        DjVoiceOption("Friendly_Person", "Friendly Person", "Tiếng Việt", "Nam", "Thân thiện"),
        DjVoiceOption("Inspiring_Man", "Inspiring Man", "Tiếng Việt", "Nam", "Truyền cảm hứng"),
        DjVoiceOption("Casual_Guy", "Casual Guy", "Tiếng Việt", "Nam", "Đời thường"),
        DjVoiceOption("Patient_Man", "Patient Man", "Tiếng Việt", "Nam", "Kiên nhẫn, chậm"),
        DjVoiceOption("Determined_Man", "Determined Man", "Tiếng Việt", "Nam", "Mạnh mẽ"),
        DjVoiceOption("Elegant_Man", "Elegant Man", "Tiếng Việt", "Nam", "Lịch lãm"),
        DjVoiceOption("Young_Knight", "Young Knight", "Tiếng Việt", "Nam", "Trẻ, sáng"),
        DjVoiceOption("Decent_Boy", "Decent Boy", "Tiếng Việt", "Nam", "Nhẹ nhàng"),
        DjVoiceOption("Imposing_Manner", "Imposing Manner", "Tiếng Việt", "Nam", "Uy lực"),
        DjVoiceOption("Abbess", "Abbess", "Tiếng Việt", "Nữ", "Trầm, trang nghiêm"),
    )

    private val azure = listOf(
        DjVoiceOption("vi-VN-HoaiMyNeural", "Hoai My", "Tiếng Việt", "Nữ", "Giọng Việt tự nhiên"),
        DjVoiceOption("vi-VN-NamMinhNeural", "Nam Minh", "Tiếng Việt", "Nam", "Giọng Việt trầm"),
        DjVoiceOption("en-US-AvaMultilingualNeural", "Ava (multilingual)", "Đa ngôn ngữ", "Nữ", "Biểu cảm"),
        DjVoiceOption("en-US-AndrewMultilingualNeural", "Andrew (multilingual)", "Đa ngôn ngữ", "Nam", "Ấm, tự nhiên"),
        DjVoiceOption("en-US-EmmaMultilingualNeural", "Emma (multilingual)", "Đa ngôn ngữ", "Nữ", "Sáng, rõ"),
        DjVoiceOption("en-US-BrianMultilingualNeural", "Brian (multilingual)", "Đa ngôn ngữ", "Nam", "Chắc, gần gũi"),
    )

    private val byEngine: Map<DjVoiceEngine, List<DjVoiceOption>> = mapOf(
        DjVoiceEngine.OPENAI to openAi,
        DjVoiceEngine.GEMINI to gemini,
        DjVoiceEngine.GROQ to groq,
        DjVoiceEngine.ELEVENLABS to elevenFallback,
        DjVoiceEngine.MINIMAX to miniMax,
        DjVoiceEngine.AZURE to azure,
    )

    fun forEngine(engine: DjVoiceEngine): List<DjVoiceOption> = byEngine[engine].orEmpty()

    fun labelFor(engine: DjVoiceEngine, voiceId: String): String {
        if (voiceId.isBlank()) return engine.label
        return forEngine(engine).firstOrNull { it.id == voiceId }?.label ?: voiceId
    }

    fun optionFor(engine: DjVoiceEngine, voiceId: String): DjVoiceOption? =
        forEngine(engine).firstOrNull { it.id == voiceId }
}

data class DjSpeechSettings(
    val engine: DjVoiceEngine = DjVoiceEngine.ANDROID,
    val voiceId: String = "",
    val model: String = "",
    val apiKey: String = "",
    val baseUrl: String = "",
    val region: String = "",
    val groupId: String = "",
    val style: DjVoiceStyle = DjVoiceStyle.WARM,
    val intensity: Int = 70,
    val fallbackToSystem: Boolean = true,
) {
    val resolvedVoiceId: String get() = voiceId.trim().ifBlank { engine.defaultVoice }
    val resolvedModel: String get() = model.trim().ifBlank { engine.defaultModel }
    val intensityFraction: Float get() = intensity.coerceIn(0, 100) / 100f

    fun missingReason(): String? = when {
        engine == DjVoiceEngine.ANDROID -> null
        engine.needsKey && apiKey.isBlank() -> "Missing API key for ${engine.label}"
        engine.needsRegion && region.isBlank() -> "Missing Azure region"
        engine.needsBaseUrl && baseUrl.isBlank() -> "Missing endpoint URL"
        engine == DjVoiceEngine.CUSTOM && resolvedVoiceId.isBlank() -> "Missing voice ID"
        engine == DjVoiceEngine.AZURE && resolvedVoiceId.isBlank() -> "Missing voice name"
        engine != DjVoiceEngine.AZURE && resolvedModel.isBlank() -> "Missing model"
        else -> null
    }

    val isUsable: Boolean get() = missingReason() == null

    /** e.g. "Google Gemini · Kore" for cards and the station screen */
    fun displayLabel(): String = when (engine) {
        DjVoiceEngine.ANDROID -> "Android TTS"
        else -> buildString {
            append(engine.label)
            val voice = resolvedVoiceId
            if (voice.isNotBlank()) {
                append(" · ")
                append(DjVoiceCatalog.labelFor(engine, voice))
            }
        }
    }
}

/** How much of the chosen style is applied; 0% is a plain neutral delivery, 100% is full character. */
fun djStylePrompt(style: DjVoiceStyle, intensity: Int): String {
    val k = intensity.coerceIn(0, 100) / 100f
    if (k <= 0.05f) return "Giọng tự nhiên, cân bằng, rõ ràng, không kịch tính."
    val level = when {
        k < 0.35f -> "nhẹ nhàng"
        k < 0.7f -> "rõ nét"
        else -> "đậm, đầy cảm xúc"
    }
    return "${style.prompt} Mức cảm xúc: ${(k * 100).roundToInt()}% ($level)."
}

fun DjVoiceStyle.effectivePitch(intensity: Int): Float {
    val k = intensity.coerceIn(0, 100) / 100f
    return 1f + (pitch - 1f) * k
}

fun DjVoiceStyle.effectiveRate(intensity: Int): Float {
    val k = intensity.coerceIn(0, 100) / 100f
    return 1f + (rate - 1f) * k
}

/** The phone's own TTS only has pitch/rate, combined with the persona's baseline delivery. */
fun androidDjPitchRate(
    settings: DjSpeechSettings,
    personaPitch: Float,
    personaRate: Float,
): Pair<Float, Float> {
    val pitch = (personaPitch * settings.style.effectivePitch(settings.intensity)).coerceIn(0.6f, 1.4f)
    val rate = (personaRate * settings.style.effectiveRate(settings.intensity)).coerceIn(0.7f, 1.2f)
    return pitch to rate
}
