// pure request/response shaping for the neural TTS providers: no Android or network code here,
// so every URL, body, SSML, hex and WAV detail can be unit-tested on the JVM

package com.mochyy.mochymusic.radio.voice

import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.roundToInt

fun openAiSpeechUrl(engine: DjVoiceEngine, typedBase: String): String {
    val fallback = when (engine) {
        DjVoiceEngine.OPENAI -> "https://api.openai.com/v1"
        DjVoiceEngine.GROQ -> "https://api.groq.com/openai/v1"
        else -> ""
    }
    val raw = typedBase.trim().ifBlank { fallback }.trimEnd('/')
    if (raw.isEmpty()) return ""
    if (raw.endsWith("/audio/speech")) return raw
    return if (raw.endsWith("/v1")) "$raw/audio/speech" else "$raw/v1/audio/speech"
}

fun geminiSpeechUrl(model: String): String =
    "https://generativelanguage.googleapis.com/v1beta/models/${model.trim()}:generateContent"

fun elevenLabsSpeechUrl(voiceId: String): String =
    "https://api.elevenlabs.io/v1/text-to-speech/${voiceId.trim()}?output_format=mp3_44100_128"

fun elevenLabsVoicesUrl(): String = "https://api.elevenlabs.io/v1/voices"

fun miniMaxSpeechUrl(groupId: String): String {
    val base = "https://api.minimax.io/v1/t2a_v2"
    val group = groupId.trim()
    return if (group.isEmpty()) base else "$base?GroupId=$group"
}

fun azureSpeechUrl(region: String): String =
    "https://${region.trim().lowercase(Locale.US)}.tts.speech.microsoft.com/cognitiveservices/v1"

fun azureVoicesUrl(region: String): String =
    "https://${region.trim().lowercase(Locale.US)}.tts.speech.microsoft.com/cognitiveservices/voices/list"

/** Only the OpenAI-compatible engines use this body; Groq requests WAV and ignores instructions. */
fun openAiSpeechBody(
    engine: DjVoiceEngine,
    model: String,
    voice: String,
    text: String,
    instructions: String,
): String = buildJsonObject {
    put("model", model)
    put("voice", voice)
    put("input", text)
    put("response_format", if (engine == DjVoiceEngine.GROQ) "wav" else "mp3")
    val canInstruct = engine == DjVoiceEngine.CUSTOM ||
        (engine == DjVoiceEngine.OPENAI && model.startsWith("gpt-4o"))
    if (canInstruct && instructions.isNotBlank()) {
        put("instructions", instructions)
    }
}.toString()

fun geminiSpeechBody(
    voice: String,
    prompt: String,
    text: String,
): String = buildJsonObject {
    putJsonArray("contents") {
        addJsonObject {
            putJsonArray("parts") {
                addJsonObject {
                    put("text", "$prompt\n\nĐọc đoạn sau với giọng tự nhiên như người thật: $text")
                }
            }
        }
    }
    putJsonObject("generationConfig") {
        putJsonArray("responseModalities") { add("AUDIO") }
        putJsonObject("speechConfig") {
            putJsonObject("voiceConfig") {
                putJsonObject("prebuiltVoiceConfig") { put("voiceName", voice) }
            }
        }
    }
}.toString()

fun elevenLabsSpeechBody(
    text: String,
    model: String,
    style: DjVoiceStyle,
    intensity: Int,
): String {
    val k = intensity.coerceIn(0, 100) / 100f
    val styleValue = (style.elevenStyle * k).coerceIn(0f, 1f)
    val stability = (0.85f - 0.35f * k * style.elevenStyle).coerceIn(0.1f, 0.9f)
    return buildJsonObject {
        put("text", text)
        put("model_id", model)
        putJsonObject("voice_settings") {
            put("stability", stability.toDouble())
            put("similarity_boost", 0.8)
            put("style", styleValue.toDouble())
            put("use_speaker_boost", true)
        }
    }.toString()
}

fun miniMaxSpeechBody(
    text: String,
    model: String,
    voice: String,
    style: DjVoiceStyle,
    intensity: Int,
    languageBoost: String = "Vietnamese",
): String {
    val k = intensity.coerceIn(0, 100) / 100f
    val speed = style.effectiveRate(intensity).coerceIn(0.5f, 2f)
    val pitch = ((style.effectivePitch(intensity) - 1f) * 12f).roundToInt().coerceIn(-12, 12)
    val emotion = if (k <= 0.05f) "neutral" else style.minimaxEmotion
    return buildJsonObject {
        put("model", model)
        put("text", text)
        put("stream", false)
        put("output_format", "hex")
        put("language_boost", languageBoost)
        putJsonObject("voice_setting") {
            put("voice_id", voice)
            put("speed", speed.toDouble())
            put("vol", 1.0)
            put("pitch", pitch)
            put("emotion", emotion)
        }
        putJsonObject("audio_setting") {
            put("sample_rate", 32000)
            put("bitrate", 128000)
            put("format", "mp3")
            put("channel", 1)
        }
    }.toString()
}

fun signedPercent(percent: Int): String = when {
    percent > 0 -> "+$percent%"
    percent < 0 -> "$percent%"
    else -> "+0%"
}

fun xmlEscape(text: String): String = buildString(text.length + 16) {
    for (ch in text) {
        when (ch) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&apos;")
            else -> append(ch)
        }
    }
}

fun azureSsml(
    text: String,
    voice: String,
    style: DjVoiceStyle,
    intensity: Int,
    includeStyle: Boolean = true,
): String {
    val k = intensity.coerceIn(0, 100) / 100f
    val lang = if (voice.startsWith("vi-", ignoreCase = true)) "vi-VN" else "en-US"
    val rate = ((style.effectiveRate(intensity) - 1f) * 100f).roundToInt()
    val pitch = ((style.effectivePitch(intensity) - 1f) * 100f).roundToInt()
    val prosody = "<prosody rate=\"${signedPercent(rate)}\" pitch=\"${signedPercent(pitch)}\">${xmlEscape(text)}</prosody>"
    val body = if (includeStyle && style.azureStyle != null) {
        val degree = String.format(Locale.US, "%.2f", 0.6f + 1.2f * k)
        "<mstts:express-as style=\"${style.azureStyle}\" styledegree=\"$degree\">$prosody</mstts:express-as>"
    } else {
        prosody
    }
    return "<speak version=\"1.0\" xmlns=\"http://www.w3.org/2001/10/synthesis\" " +
        "xmlns:mstts=\"https://www.w3.org/2001/mstts\" xml:lang=\"$lang\">" +
        "<voice name=\"${xmlEscape(voice)}\">$body</voice></speak>"
}

fun hexToBytes(hex: String): ByteArray? {
    val clean = hex.filterNot { it.isWhitespace() }
    if (clean.isEmpty() || clean.length % 2 != 0) return null
    val out = ByteArray(clean.length / 2)
    for (i in out.indices) {
        val hi = Character.digit(clean[i * 2], 16)
        val lo = Character.digit(clean[i * 2 + 1], 16)
        if (hi < 0 || lo < 0) return null
        out[i] = ((hi shl 4) or lo).toByte()
    }
    return out
}

/** Gemini TTS answers raw 16-bit mono PCM; wrap it in a WAV header so MediaPlayer can play it. */
fun wavFromPcm16(pcm: ByteArray, sampleRate: Int = 24_000): ByteArray {
    val dataSize = pcm.size
    val buffer = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
    buffer.put("RIFF".toByteArray(Charsets.US_ASCII))
    buffer.putInt(36 + dataSize)
    buffer.put("WAVE".toByteArray(Charsets.US_ASCII))
    buffer.put("fmt ".toByteArray(Charsets.US_ASCII))
    buffer.putInt(16)
    buffer.putShort(1)
    buffer.putShort(1)
    buffer.putInt(sampleRate)
    buffer.putInt(sampleRate * 2)
    buffer.putShort(2)
    buffer.putShort(16)
    buffer.put("data".toByteArray(Charsets.US_ASCII))
    buffer.putInt(dataSize)
    buffer.put(pcm)
    return buffer.array()
}

/** Reads the rate out of a Gemini mime type like audio/L16;codec=pcm;rate=24000. */
fun pcmSampleRate(mimeType: String?, default: Int = 24_000): Int {
    val match = Regex("rate=(\\d+)").find(mimeType.orEmpty()) ?: return default
    return match.groupValues[1].toIntOrNull()?.takeIf { it in 8_000..96_000 } ?: default
}
