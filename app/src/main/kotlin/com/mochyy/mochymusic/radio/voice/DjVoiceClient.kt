// the network half of the radio's voice: one client that speaks every supported neural TTS API,
// with a small retry policy and no Android playback concerns (DjSpeaker owns those)

package com.mochyy.mochymusic.radio.voice

import android.util.Base64
import com.mochyy.mochymusic.api.TranslationProviders
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

class DjVoiceException(message: String) : Exception(message)

data class DjSpeechAudio(
    val bytes: ByteArray,
    val extension: String,
    val contentType: String = "",
)

class DjVoiceClient {
    private val client by lazy {
        com.mochyy.mochymusic.utils.AppProxy.sharedClient.newBuilder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    suspend fun synthesize(settings: DjSpeechSettings, text: String): Result<DjSpeechAudio> =
        withContext(Dispatchers.IO) {
            runCatching {
                if (text.isBlank()) throw DjVoiceException("Nothing to read")
                when (settings.engine) {
                    DjVoiceEngine.ANDROID -> throw DjVoiceException("Android TTS does not use the network")
                    DjVoiceEngine.OPENAI, DjVoiceEngine.GROQ, DjVoiceEngine.CUSTOM -> openAiLike(settings, text)
                    DjVoiceEngine.GEMINI -> gemini(settings, text)
                    DjVoiceEngine.ELEVENLABS -> elevenLabs(settings, text)
                    DjVoiceEngine.MINIMAX -> miniMax(settings, text)
                    DjVoiceEngine.AZURE -> azure(settings, text)
                }
            }
        }

    suspend fun fetchVoices(
        engine: DjVoiceEngine,
        apiKey: String,
        region: String,
    ): Result<List<DjVoiceOption>> = withContext(Dispatchers.IO) {
        runCatching {
            when (engine) {
                DjVoiceEngine.ELEVENLABS -> fetchElevenLabsVoices(apiKey)
                DjVoiceEngine.AZURE -> fetchAzureVoices(apiKey, region)
                else -> DjVoiceCatalog.forEngine(engine)
            }
        }
    }

    private fun openAiLike(settings: DjSpeechSettings, text: String): DjSpeechAudio {
        val engine = settings.engine
        val provider = engine.label
        val url = openAiSpeechUrl(engine, settings.baseUrl).toHttpUrlOrNull()
            ?: throw DjVoiceException("Invalid $provider endpoint")
        if (!TranslationProviders.allowsUrl(url)) {
            throw DjVoiceException("$provider endpoint must use HTTPS (plain HTTP only for localhost / home network)")
        }
        val instructions = if (engine.supportsStyle) djStylePrompt(settings.style, settings.intensity) else ""
        val fallbackExt = if (engine == DjVoiceEngine.GROQ) "wav" else "mp3"

        fun request(includeInstructions: Boolean): Request {
            val payload = openAiSpeechBody(
                engine = engine,
                model = settings.resolvedModel,
                voice = settings.resolvedVoiceId,
                text = text,
                instructions = if (includeInstructions) instructions else "",
            ).toRequestBody(JsonMedia)
            val builder = Request.Builder()
                .url(url)
                .header("Accept", "audio/*")
                .post(payload)
            if (settings.apiKey.isNotBlank()) builder.header("Authorization", "Bearer ${settings.apiKey.trim()}")
            return builder.build()
        }

        val first = executeWithRetry { request(true) }
        if (!first.ok && engine == DjVoiceEngine.CUSTOM && first.code in listOf(400, 404, 422) && instructions.isNotBlank()) {
            // some OpenAI-compatible servers reject the optional instructions field; retry with plain input
            return parseRawAudio(executeWithRetry { request(false) }, provider, fallbackExt)
        }
        return parseRawAudio(first, provider, fallbackExt)
    }

    private fun gemini(settings: DjSpeechSettings, text: String): DjSpeechAudio {
        val url = geminiSpeechUrl(settings.resolvedModel).toHttpUrlOrNull()
            ?: throw DjVoiceException("Invalid Gemini endpoint")
        if (!TranslationProviders.allowsUrl(url)) throw DjVoiceException("Gemini endpoint must use HTTPS")
        val body = geminiSpeechBody(
            voice = settings.resolvedVoiceId,
            prompt = djStylePrompt(settings.style, settings.intensity),
            text = text,
        ).toRequestBody(JsonMedia)
        val reply = executeWithRetry {
            Request.Builder()
                .url(url)
                .header("x-goog-api-key", settings.apiKey.trim())
                .header("Accept", "application/json")
                .post(body)
                .build()
        }
        val ok = reply.requireOk("Gemini")
        val root = runCatching { json.parseToJsonElement(ok.bytes.decodeToString()).jsonObject }
            .getOrElse { throw DjVoiceException("Gemini returned an unreadable reply") }
        (root["error"] as? JsonObject)?.let { err ->
            throw DjVoiceException("Gemini: ${err.str("message")?.take(240) ?: err.toString()}")
        }
        val part = (root["candidates"] as? JsonArray)?.firstOrNull()?.let { it as? JsonObject }
            ?.get("content")?.let { it as? JsonObject }
            ?.get("parts")?.let { it as? JsonArray }
            ?.firstOrNull()?.let { it as? JsonObject }
        val inline = part?.get("inlineData")?.let { it as? JsonObject }
        val data = inline.str("data") ?: throw DjVoiceException("Gemini returned no audio")
        val mime = inline.str("mimeType").orEmpty()
        val bytes = runCatching { Base64.decode(data, Base64.DEFAULT) }
            .getOrElse { throw DjVoiceException("Gemini audio could not be decoded") }
        if (bytes.isEmpty()) throw DjVoiceException("Gemini returned empty audio")
        val isRiff = bytes.size >= 4 &&
            bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte()
        return when {
            mime.contains("wav", ignoreCase = true) || isRiff ->
                DjSpeechAudio(bytes, "wav", "audio/wav")
            mime.contains("mpeg", ignoreCase = true) || mime.contains("mp3", ignoreCase = true) ->
                DjSpeechAudio(bytes, "mp3", "audio/mpeg")
            else -> DjSpeechAudio(wavFromPcm16(bytes, pcmSampleRate(mime)), "wav", "audio/wav")
        }
    }

    private fun elevenLabs(settings: DjSpeechSettings, text: String): DjSpeechAudio {
        val url = elevenLabsSpeechUrl(settings.resolvedVoiceId).toHttpUrlOrNull()
            ?: throw DjVoiceException("Invalid ElevenLabs endpoint")
        if (!TranslationProviders.allowsUrl(url)) throw DjVoiceException("ElevenLabs endpoint must use HTTPS")
        val body = elevenLabsSpeechBody(text, settings.resolvedModel, settings.style, settings.intensity)
            .toRequestBody(JsonMedia)
        val reply = executeWithRetry {
            Request.Builder()
                .url(url)
                .header("xi-api-key", settings.apiKey.trim())
                .header("Accept", "audio/mpeg")
                .post(body)
                .build()
        }
        return parseRawAudio(reply, "ElevenLabs", "mp3")
    }

    private fun miniMax(settings: DjSpeechSettings, text: String): DjSpeechAudio {
        val url = miniMaxSpeechUrl(settings.groupId).toHttpUrlOrNull()
            ?: throw DjVoiceException("Invalid MiniMax endpoint")
        if (!TranslationProviders.allowsUrl(url)) throw DjVoiceException("MiniMax endpoint must use HTTPS")
        val body = miniMaxSpeechBody(
            text = text,
            model = settings.resolvedModel,
            voice = settings.resolvedVoiceId,
            style = settings.style,
            intensity = settings.intensity,
        ).toRequestBody(JsonMedia)
        val reply = executeWithRetry {
            Request.Builder()
                .url(url)
                .header("Authorization", "Bearer ${settings.apiKey.trim()}")
                .header("Accept", "application/json")
                .post(body)
                .build()
        }
        val ok = reply.requireOk("MiniMax")
        val root = runCatching { json.parseToJsonElement(ok.bytes.decodeToString()).jsonObject }
            .getOrElse { throw DjVoiceException("MiniMax returned an unreadable reply") }
        val base = root["base_resp"] as? JsonObject
        val status = base.str("status_code")
        if (status != null && status != "0") {
            throw DjVoiceException("MiniMax $status: ${base.str("status_msg").orEmpty()}")
        }
        val hex = (root["data"] as? JsonObject).str("audio") ?: throw DjVoiceException("MiniMax returned no audio")
        val bytes = hexToBytes(hex) ?: throw DjVoiceException("MiniMax audio could not be decoded")
        return DjSpeechAudio(bytes, "mp3", "audio/mpeg")
    }

    private fun azure(settings: DjSpeechSettings, text: String): DjSpeechAudio {
        val region = settings.region.trim().lowercase(Locale.US)
        if (!Regex("^[a-z0-9]+$").matches(region)) throw DjVoiceException("Invalid Azure region")
        val url = azureSpeechUrl(region).toHttpUrlOrNull() ?: throw DjVoiceException("Invalid Azure endpoint")
        if (!TranslationProviders.allowsUrl(url)) throw DjVoiceException("Azure endpoint must use HTTPS")

        fun request(includeStyle: Boolean): Request {
            val ssml = azureSsml(
                text = text,
                voice = settings.resolvedVoiceId,
                style = settings.style,
                intensity = settings.intensity,
                includeStyle = includeStyle,
            )
            return Request.Builder()
                .url(url)
                .header("Ocp-Apim-Subscription-Key", settings.apiKey.trim())
                .header("Content-Type", "application/ssml+xml")
                .header("X-Microsoft-OutputFormat", "audio-24khz-48kbitrate-mono-mp3")
                .header("User-Agent", "MochyMusic")
                .post(ssml.toRequestBody(SsmlMedia))
                .build()
        }

        val first = executeWithRetry { request(true) }
        if (!first.ok && first.code in listOf(400, 422)) {
            // not every Azure voice supports express-as styles; fall back to plain prosody
            return parseRawAudio(executeWithRetry { request(false) }, "Azure", "mp3")
        }
        return parseRawAudio(first, "Azure", "mp3")
    }

    private fun parseRawAudio(reply: Reply, provider: String, fallbackExtension: String): DjSpeechAudio {
        val ok = reply.requireOk(provider)
        if (ok.bytes.isEmpty()) throw DjVoiceException("$provider returned empty audio")
        val contentType = ok.contentType.substringBefore(';').trim().lowercase(Locale.US)
        if (contentType.contains("json") || ok.bytes.firstOrNull() == '{'.code.toByte()) {
            val message = runCatching {
                val root = json.parseToJsonElement(ok.bytes.decodeToString()).jsonObject
                when (val err = root["error"]) {
                    is JsonObject -> err.str("message") ?: err.toString()
                    null -> root.str("message") ?: ok.bytes.decodeToString()
                    else -> err.toString()
                }
            }.getOrDefault(ok.bytes.decodeToString())
            throw DjVoiceException("$provider: ${message.replace(Regex("\\s+"), " ").take(240)}")
        }
        val extension = when {
            contentType.contains("wav") -> "wav"
            contentType.contains("mpeg") || contentType.contains("mp3") -> "mp3"
            contentType.contains("ogg") -> "ogg"
            contentType.contains("flac") -> "flac"
            contentType.contains("aac") -> "aac"
            else -> fallbackExtension
        }
        return DjSpeechAudio(ok.bytes, extension, ok.contentType)
    }

    private fun fetchElevenLabsVoices(apiKey: String): List<DjVoiceOption> {
        if (apiKey.isBlank()) throw DjVoiceException("Missing ElevenLabs API key")
        val reply = executeWithRetry {
            Request.Builder()
                .url(elevenLabsVoicesUrl())
                .header("xi-api-key", apiKey.trim())
                .header("Accept", "application/json")
                .get()
                .build()
        }.requireOk("ElevenLabs")
        val root = runCatching { json.parseToJsonElement(reply.bytes.decodeToString()).jsonObject }
            .getOrElse { throw DjVoiceException("ElevenLabs returned an unreadable voice list") }
        val array = root["voices"] as? JsonArray ?: return emptyList()
        return array.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val id = obj.str("voice_id") ?: return@mapNotNull null
            val name = obj.str("name") ?: id
            val labels = obj["labels"] as? JsonObject
            val language = prettyLanguage(labels.str("language"))
            val gender = prettyGender(labels.str("gender"))
            val description = labels.str("description") ?: obj.str("description").orEmpty()
            DjVoiceOption(id, name, language, gender, description)
        }
    }

    private fun fetchAzureVoices(apiKey: String, region: String): List<DjVoiceOption> {
        if (apiKey.isBlank()) throw DjVoiceException("Missing Azure API key")
        val cleanRegion = region.trim().lowercase(Locale.US)
        if (!Regex("^[a-z0-9]+$").matches(cleanRegion)) throw DjVoiceException("Invalid Azure region")
        val reply = executeWithRetry {
            Request.Builder()
                .url(azureVoicesUrl(cleanRegion))
                .header("Ocp-Apim-Subscription-Key", apiKey.trim())
                .header("Accept", "application/json")
                .get()
                .build()
        }.requireOk("Azure")
        val array = runCatching { json.parseToJsonElement(reply.bytes.decodeToString()) as? JsonArray }
            .getOrNull() ?: return emptyList()
        return array.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val id = obj.str("ShortName") ?: return@mapNotNull null
            val name = obj.str("LocalName") ?: obj.str("DisplayName") ?: id
            val locale = obj.str("Locale").orEmpty()
            DjVoiceOption(
                id = id,
                label = name,
                language = prettyLanguage(locale),
                gender = prettyGender(obj.str("Gender")),
                description = locale,
            )
        }.sortedWith(
            compareBy<DjVoiceOption>(
                { if (it.id.startsWith("vi-", ignoreCase = true)) 0 else if (it.id.contains("Multilingual", ignoreCase = true)) 1 else 2 },
                { it.language },
                { it.label },
            ),
        ).take(160)
    }

    private data class Reply(
        val code: Int,
        val contentType: String,
        val bytes: ByteArray,
    ) {
        val ok: Boolean get() = code in 200..299

        fun requireOk(provider: String): Reply {
            if (ok) return this
            throw DjVoiceException("$provider HTTP $code: ${snippet(bytes)}")
        }
    }

    private fun executeWithRetry(build: () -> Request): Reply {
        var attempt = 0
        var lastError: IOException? = null
        while (attempt < MaxAttempts) {
            attempt++
            try {
                val reply = client.newCall(build()).execute().use { response ->
                    val code = response.code
                    val bytes = response.body?.bytes() ?: ByteArray(0)
                    if ((code == 429 || code in 500..599) && attempt < MaxAttempts) {
                        Thread.sleep(retryDelayMs(response.header("Retry-After"), bytes, attempt))
                        null
                    } else {
                        Reply(code, response.header("Content-Type").orEmpty(), bytes)
                    }
                }
                if (reply != null) return reply
            } catch (e: IOException) {
                lastError = e
                if (attempt >= MaxAttempts) break
                Thread.sleep(1_000L * attempt)
            }
        }
        throw DjVoiceException("Network error: ${lastError?.message ?: "unknown"}")
    }

    private fun retryDelayMs(header: String?, body: ByteArray, attempt: Int): Long {
        header?.trim()?.toDoubleOrNull()?.let { seconds ->
            return (seconds * 1000).toLong().coerceIn(500L, 15_000L)
        }
        val text = body.decodeToString()
        Regex("try again in\\s+([0-9.]+)\\s*(ms|s)", RegexOption.IGNORE_CASE).find(text)?.let { match ->
            val value = match.groupValues[1].toDoubleOrNull() ?: 0.0
            val millis = if (match.groupValues[2].equals("ms", ignoreCase = true)) value else value * 1000
            return millis.toLong().coerceIn(500L, 15_000L)
        }
        return (800L * attempt).coerceAtMost(5_000L)
    }

    private fun JsonObject?.str(key: String): String? = (this?.get(key) as? JsonPrimitive)?.contentOrNull

    private fun prettyLanguage(raw: String?): String {
        val value = raw.orEmpty().trim()
        val lower = value.lowercase(Locale.US)
        return when {
            lower.isEmpty() -> ""
            lower == "vi" || lower.startsWith("vi-") || lower == "vietnamese" -> "Tiếng Việt"
            lower.startsWith("en") -> "Tiếng Anh"
            else -> value
        }
    }

    private fun prettyGender(raw: String?): String = when (raw.orEmpty().trim().lowercase(Locale.US)) {
        "female", "woman", "f" -> "Nữ"
        "male", "man", "m" -> "Nam"
        else -> raw.orEmpty().trim()
    }

    companion object {
        private const val MaxAttempts = 3
        private val JsonMedia = "application/json; charset=utf-8".toMediaType()
        private val SsmlMedia = "application/ssml+xml; charset=utf-8".toMediaType()

        private fun snippet(bytes: ByteArray): String {
            val text = bytes.decodeToString().replace(Regex("\\s+"), " ").trim()
            return text.take(240).ifBlank { "no response body" }
        }

        /** Stable cache filename for one text + one full voice configuration. */
        fun cacheKey(settings: DjSpeechSettings, text: String): String {
            val payload = listOf(
                settings.engine.id,
                settings.resolvedVoiceId,
                settings.resolvedModel,
                settings.style.id,
                settings.intensity.coerceIn(0, 100).toString(),
                settings.baseUrl.trim(),
                settings.region.trim().lowercase(Locale.US),
                settings.groupId.trim(),
                text,
            ).joinToString("\u001f")
            val digest = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8))
            val digits = "0123456789abcdef"
            val out = CharArray(digest.size * 2)
            digest.forEachIndexed { index, byte ->
                val value = byte.toInt() and 0xFF
                out[index * 2] = digits[value ushr 4]
                out[index * 2 + 1] = digits[value and 0x0F]
            }
            return String(out)
        }
    }
}
