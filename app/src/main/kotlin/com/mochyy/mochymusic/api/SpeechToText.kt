// SpeechToText.kt

package com.mochyy.mochymusic.api

import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

// the listening half of the AI lyricist: a speech-to-text model hears a slice of the recording and answers with the
// sung words and their own start and end times, which is what lets the lyrics page light each word as it is sung
object SpeechToText {
    class Word(
        val text: String,
        /** Milliseconds from the start of the slice that was sent. */
        val startMs: Long,
        val endMs: Long,
    )

    class Result(
        val language: String?,
        val words: List<Word>,
        /** Sentence sized pieces, used when the model does not give word times. */
        val segments: List<Word>,
        /**
         * The model's own average log probability for the kept segments, when it reports one. A low value means the
         * model itself was unsure, which is how a Vietnamese line heard as Chinese can be told apart from real Chinese.
         */
        val avgLogprob: Double? = null,
        /** How many segments the provider sent before filtering, so a failure can say how much was dropped. */
        val segmentsTotal: Int = 0,
    )

    /** A heard slice, or the reason the provider would not hear it, so the page can say what went wrong. */
    class Outcome(val result: Result?, val error: String?)

    /** A second provider tried with the same slice only when the primary one gave no answer at all. */
    class Fallback(
        val provider: String,
        val endpoint: String,
        val apiKey: String,
        val model: String,
    )

    private val client by lazy {
        OkHttpClient.Builder()
            .dispatcher(com.mochyy.mochymusic.utils.AppProxy.dispatcher)
            .connectionPool(com.mochyy.mochymusic.utils.AppProxy.connectionPool)
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .build()
    }
    private val JSON = "application/json; charset=utf-8".toMediaType()

    /** The providers that can actually hear a recording, in the order the settings row shows them. */
    val listeningProviders = listOf("Gemini", "Groq", "OpenRouter", "OpenAI", "Mistral", "Custom")

    fun canListen(provider: String): Boolean = provider in listeningProviders

    /**
     * The speech-to-text model a provider serves by default.
     *
     * Every provider names its model differently, so a blank setting means this list rather than one name that only
     * fits the provider it was written for.
     */
    fun defaultModel(provider: String): String = when (provider) {
        "OpenRouter" -> "openai/whisper-large-v3"
        "Groq" -> "whisper-large-v3"
        "Mistral" -> "voxtral-mini-latest"
        // gemini has no /audio/transcriptions endpoint; it hears through generateContent, and Gemini Transcribe 1
        // returns per-word offsets directly instead of asking a chat model to invent times
        "Gemini" -> "gemini-transcribe-1"
        else -> "whisper-1"
    }

    /** Whether a Gemini model name is one of the dedicated transcription models. */
    fun isGeminiTranscribeModel(model: String): Boolean = model.contains("transcribe", ignoreCase = true)

    /**
     * The Groq listener used as a backup when Gemini fails or its quota is spent.
     *
     * Only a Gemini setup gets it, and only once a separate Groq key is saved, so a Groq key pasted for the main
     * provider never changes how another provider behaves.
     */
    fun fallbackFor(provider: String, groqKey: String): Fallback? {
        if (provider != "Gemini") return null
        val key = groqKey.trim()
        if (key.isBlank()) return null
        return Fallback(
            provider = "Groq",
            endpoint = endpoint(TranslationProviders.chatUrl("Groq", "")),
            apiKey = key,
            model = defaultModel("Groq"),
        )
    }

    /**
     * The model to ask for: the typed one when it fits the provider, its own default otherwise.
     *
     * A leftover whisper name under Gemini would 404, which is exactly the "I pasted my key and nothing happened"
     * case, so it is replaced instead of sent.
     */
    fun modelFor(provider: String, typed: String): String {
        val chosen = typed.trim()
        if (chosen.isBlank()) return defaultModel(provider)
        if (provider == "Gemini" && !chosen.contains("gemini", ignoreCase = true)) return defaultModel(provider)
        // a chat model pasted here cannot hear audio at all; groq's only audio models are whisper ones, so a
        // leftover chat model name would 404 every slice
        if (provider == "Groq" && !chosen.contains("whisper", ignoreCase = true)) return defaultModel(provider)
        return chosen.removePrefix("models/")
    }

    /** The transcription address for a chat endpoint: the AI provider's own base, with its own last part swapped. */
    fun endpoint(chatUrl: String): String {
        val trimmed = chatUrl.trim().trimEnd('/')
        if (trimmed.endsWith("/audio/transcriptions")) return trimmed
        val base = when {
            trimmed.endsWith("/chat/completions") -> trimmed.removeSuffix("/chat/completions")
            trimmed.isBlank() -> "https://openrouter.ai/api/v1"
            else -> trimmed
        }
        return "$base/audio/transcriptions"
    }

    /**
     * Sends one wav slice to a whisper style endpoint and reads back what was heard.
     *
     * Word times are asked for first; a model that cannot give them is asked for sentence times, and one that cannot
     * do that either still returns its plain transcript so a line timed version can be written. Null means the answer
     * never came or had nothing in it, and the caller moves on to another source.
     */
    suspend fun transcribe(
        audio: ByteArray,
        format: String,
        endpoint: String,
        apiKey: String,
        model: String,
        prompt: String? = null,
        language: String? = null,
    ): Result? = transcribeOutcome(audio, format, endpoint, apiKey, model, prompt, language).result

    /**
     * The same call, keeping the provider's own error so the lyrics page can show why nothing was heard.
     *
     * [fallback] is only spent when the primary provider gave no answer at all for the slice; a slice the model heard
     * and found silent is still a successful answer.
     */
    suspend fun transcribeOutcome(
        audio: ByteArray,
        format: String,
        endpoint: String,
        apiKey: String,
        model: String,
        prompt: String? = null,
        language: String? = null,
        languageHints: List<String> = emptyList(),
        fallback: Fallback? = null,
    ): Outcome = withContext(Dispatchers.IO) {
        transcribeWithFallback(
            fallback = fallback,
            primary = {
                transcribePrimary(
                    audio = audio,
                    format = format,
                    endpoint = endpoint,
                    apiKey = apiKey,
                    model = model,
                    prompt = prompt,
                    language = language,
                    languageHints = languageHints,
                    // a primary with a backup does not sit out every long backoff: the backup hears the slice sooner
                    maxRounds = if (fallback != null) 2 else MaxTranscribeRounds,
                )
            },
            secondary = { backup ->
                transcribePrimary(
                    audio = audio,
                    format = format,
                    endpoint = backup.endpoint,
                    apiKey = backup.apiKey,
                    model = backup.model,
                    prompt = prompt,
                    language = language,
                    languageHints = languageHints,
                    maxRounds = MaxTranscribeRounds,
                )
            },
        )
    }

    /** Runs the backup only when the primary produced no result, and reports both reasons when both fail. */
    internal suspend fun transcribeWithFallback(
        fallback: Fallback?,
        primary: suspend () -> Outcome,
        secondary: suspend (Fallback) -> Outcome,
    ): Outcome {
        val first = try {
            primary()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Outcome(null, e.message?.take(160) ?: "error")
        }
        if (first.result != null) return first
        if (fallback == null || fallback.apiKey.isBlank() || fallback.endpoint.isBlank()) return first
        val second = try {
            secondary(fallback)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Outcome(null, e.message?.take(160) ?: "error")
        }
        if (second.result != null) return second
        val firstError = first.error?.takeIf { it.isNotBlank() } ?: "no answer"
        val secondError = second.error?.takeIf { it.isNotBlank() } ?: "no answer"
        return Outcome(null, "$firstError · ${fallback.provider.ifBlank { "fallback" }}: $secondError")
    }

    private suspend fun transcribePrimary(
        audio: ByteArray,
        format: String,
        endpoint: String,
        apiKey: String,
        model: String,
        prompt: String?,
        language: String?,
        languageHints: List<String>,
        maxRounds: Int,
    ): Outcome {
        val url = endpoint.toHttpUrlOrNull() ?: return Outcome(null, "bad address")
        if (!TranslationProviders.allowsUrl(url)) return Outcome(null, "blocked address")
        if (audio.isEmpty() || model.isBlank()) return Outcome(null, "empty request")

        // a forced retry language wins over the list picked in the settings; whisper endpoints take one, so the
        // first picked language is their hint while Gemini gets the whole list
        val forced = language?.trim()?.takeIf { it.isNotBlank() }
        val hints = if (forced != null) listOf(forced) else languageHints.map { it.trim() }.filter { it.isNotBlank() }
        val whisperLanguage = forced ?: hints.firstOrNull()

        val encoded = Base64.encodeToString(audio, Base64.NO_WRAP)
        if (url.host.endsWith(GeminiHost)) {
            return if (isGeminiTranscribeModel(model)) {
                geminiTranscribe(encoded, format, apiKey, model, endpoint, hints, maxRounds)
            } else {
                gemini(encoded, apiKey, model, endpoint, prompt, hints, maxRounds)
            }
        }

        // OpenRouter reads the base64 json shape, the OpenAI compatible providers read a form upload; the shape the
        // address is known for goes first and the other one after it, then without word times in case that is what
        // the model objects to
        val jsonAttempts = listOf(true, false).map { words ->
            body(encoded, format, model, prompt, whisperLanguage, words).toRequestBody(JSON)
        }
        val formAttempts = listOf(true, false).map { words ->
            multipart(audio, format, model, prompt, whisperLanguage, words)
        }
        val attempts = if (url.host.endsWith(OpenRouterHost)) jsonAttempts + formAttempts else formAttempts + jsonAttempts
        var error: String? = null
        var retryAfterMs: Long? = null
        var waited = 0L
        // a free tier answers 429 under load, especially on the per-minute window: wait the reset out instead of
        // losing the slice (and never let the caller save a partial lyric from the slices heard before it)
        var round = 0
        while (round < maxRounds) {
            retryAfterMs = null
            for (requestBody in attempts) {
                val reply = post(url.toString(), apiKey, requestBody, bearer = true)
                if (reply.body == null) {
                    error = reply.error ?: error
                    retryAfterMs = reply.retryAfterMs
                    // another request shape cannot fix a rate limit or a rejected key, so stop wasting calls
                    if (isBusyError(reply.error) || isPermanentProviderError(reply.error)) break
                    continue
                }
                parse(reply.body)?.let { return Outcome(it, null) }
                error = "unreadable answer"
            }
            val wait = transcribeRetryDelayMs(error, retryAfterMs, round) ?: break
            if (waited + wait > MaxTranscribeTotalWaitMs) break
            delay(wait)
            waited += wait
            round++
        }
        return Outcome(null, error ?: "no answer")
    }

    private fun body(
        encoded: String,
        format: String,
        model: String,
        prompt: String?,
        language: String?,
        words: Boolean,
    ): String = JSONObject().apply {
        put("model", model)
        put("input_audio", JSONObject().apply {
            put("data", encoded)
            put("format", format)
        })
        put("response_format", "verbose_json")
        if (words) put("timestamp_granularities", JSONArray().put("word"))
        put("temperature", 0)
        if (!prompt.isNullOrBlank()) put("prompt", prompt.take(900))
        if (!language.isNullOrBlank()) put("language", language)
    }.toString()

    // the same request as an OpenAI style form upload: the file, the model, and the word times asked for as a list
    private fun multipart(
        audio: ByteArray,
        format: String,
        model: String,
        prompt: String?,
        language: String?,
        words: Boolean,
    ): RequestBody {
        val builder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("model", model)
            .addFormDataPart("response_format", "verbose_json")
            .addFormDataPart("temperature", "0")
            .addFormDataPart("file", "audio.$format", audio.toRequestBody("audio/$format".toMediaType()))
        if (words) builder.addFormDataPart("timestamp_granularities[]", "word")
        if (!prompt.isNullOrBlank()) builder.addFormDataPart("prompt", prompt.take(900))
        if (!language.isNullOrBlank()) builder.addFormDataPart("language", language)
        return builder.build()
    }

    // Gemini's OpenAI compatible layer has no transcription route, so the audio goes to generateContent inline and the
    // model is asked for the same verbose json shape the whisper endpoints return
    private suspend fun gemini(
        encoded: String,
        apiKey: String,
        model: String,
        chatUrl: String,
        prompt: String?,
        languages: List<String>,
        maxRounds: Int,
    ): Outcome {
        val base = geminiBase(chatUrl) ?: return Outcome(null, "bad address")
        val name = model.removePrefix("models/")
        val url = "$base/models/$name:generateContent"
        val instruction = buildString {
            appendLine("You transcribe sung audio into timed lyrics.")
            appendLine("Answer with JSON only, no markdown, in this exact shape:")
            appendLine("""{"language":"<code>","text":"<full transcript>","words":[{"text":"<word>","start":<seconds>,"end":<seconds>}]}""")
            appendLine("Rules:")
            appendLine("- Transcribe only the words that are actually sung, in their original language and order.")
            appendLine("- Never translate, summarise, rewrite, or add commentary.")
            appendLine("- Ignore music, applause, noise, and speech that is not sung.")
            appendLine("- start and end are seconds from the beginning of this audio clip.")
            appendLine("- Keep one word per entry, punctuation may stay attached.")
            appendLine("- If you cannot time each word, return segments instead: {\"segments\":[{\"text\":\"<line>\",\"start\":0.0,\"end\":0.0}]}")
            if (languages.isNotEmpty()) {
                appendLine("- The words being sung are mainly in: ${languages.joinToString(", ")}. Do not translate them.")
            }
            if (!prompt.isNullOrBlank()) append("Title and artist hint: ").append(prompt.take(220))
        }

        // the structured flag is dropped on the retry: a model that rejects responseMimeType still hears the audio
        var error: String? = null
        var retryAfterMs: Long? = null
        var waited = 0L
        var round = 0
        while (round < maxRounds) {
            retryAfterMs = null
            for (structured in listOf(true, false)) {
                val reply = post(url, apiKey, geminiBody(encoded, instruction, structured), bearer = false)
                if (reply.body == null) {
                    error = reply.error ?: error
                    retryAfterMs = reply.retryAfterMs
                    if (isBusyError(reply.error) || isPermanentProviderError(reply.error)) break
                    continue
                }
                val answer = geminiAnswer(reply.body)
                if (answer.second != null) {
                    error = answer.second
                    if (isBusyError(answer.second) || isPermanentProviderError(answer.second)) break
                    continue
                }
                answer.first?.let { parseGemini(it) }?.let { return Outcome(it, null) }
                error = "unreadable answer"
            }
            val wait = transcribeRetryDelayMs(error, retryAfterMs, round) ?: break
            if (waited + wait > MaxTranscribeTotalWaitMs) break
            delay(wait)
            waited += wait
            round++
        }
        return Outcome(null, error ?: "no answer")
    }

    // Gemini Transcribe 1 answers with audioTranscription parts whose words carry their own start and end offsets
    // ("0.100s"), so no chat model has to invent word times for the lyrics
    private suspend fun geminiTranscribe(
        encoded: String,
        format: String,
        apiKey: String,
        model: String,
        chatUrl: String,
        languages: List<String>,
        maxRounds: Int,
    ): Outcome {
        val base = geminiBase(chatUrl) ?: return Outcome(null, "bad address")
        val name = model.removePrefix("models/")
        val url = "$base/models/$name:generateContent"
        val body = geminiTranscribeBody(encoded, format, languages).toRequestBody(JSON)
        var error: String? = null
        var retryAfterMs: Long? = null
        var waited = 0L
        var round = 0
        while (round < maxRounds) {
            retryAfterMs = null
            var heard: Result? = null
            val reply = post(url, apiKey, body, bearer = false)
            if (reply.body == null) {
                error = reply.error ?: error
                retryAfterMs = reply.retryAfterMs
            } else {
                val answer = parseGeminiTranscribeResponse(reply.body)
                if (answer.second != null) {
                    error = answer.second
                } else if (answer.first != null) {
                    heard = answer.first
                } else {
                    error = "unreadable answer"
                }
            }
            if (heard != null) return Outcome(heard, null)
            val wait = transcribeRetryDelayMs(error, retryAfterMs, round) ?: break
            if (waited + wait > MaxTranscribeTotalWaitMs) break
            delay(wait)
            waited += wait
            round++
        }
        return Outcome(null, error ?: "no answer")
    }

    /** The generateContent body for Gemini Transcribe 1: the slice plus the picked language hints. */
    internal fun geminiTranscribeBody(encoded: String, format: String, languages: List<String>): String =
        buildJsonObject {
            putJsonArray("contents") {
                addJsonObject {
                    put("role", "user")
                    putJsonArray("parts") {
                        addJsonObject {
                            putJsonObject("inline_data") {
                                put("mime_type", "audio/$format")
                                put("data", encoded)
                            }
                        }
                    }
                }
            }
            putJsonObject("generationConfig") {
                putJsonObject("audioTranscriptionConfig") {
                    put("wordTimestamp", true)
                    val codes = languages.mapNotNull { bcp47Language(it) }.distinct()
                    if (codes.isNotEmpty()) {
                        putJsonArray("languageCodes") { codes.forEach { add(it) } }
                    }
                }
            }
        }.toString()

    /**
     * The text and words of a Gemini Transcribe 1 answer, or the reason it refused.
     *
     * The API puts every spoken stretch in its own part, so the parts are merged into one transcript and one word
     * list. An answer with no words still returns its text, and a slice where nothing was sung is an empty result,
     * not a provider failure.
     */
    internal fun parseGeminiTranscribeResponse(raw: String): Pair<Result?, String?> {
        val root = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull()
            ?: return null to "unreadable answer"
        root["error"]?.let { element ->
            val message = (element as? JsonObject)?.get("message").jsonPrimitiveOrNull()?.contentOrNull
                ?: element.jsonPrimitiveOrNull()?.contentOrNull
            if (!message.isNullOrBlank()) return null to message.take(220)
        }
        root["promptFeedback"]?.let { element ->
            val reason = (element as? JsonObject)?.get("blockReason").jsonPrimitiveOrNull()?.contentOrNull
            if (!reason.isNullOrBlank()) return null to "blocked: $reason"
        }
        val parts = root["candidates"].jsonArrayOrNull()
            ?.firstOrNull().jsonObjectOrNull()
            ?.get("content").jsonObjectOrNull()
            ?.get("parts").jsonArrayOrNull()
            ?: return null to "no answer"

        val words = ArrayList<Word>()
        val texts = ArrayList<String>()
        var language: String? = null
        var sawTranscription = false
        for (element in parts) {
            val part = element.jsonObjectOrNull() ?: continue
            val transcription = (part["audioTranscription"] ?: part["audio_transcription"]).jsonObjectOrNull()
            if (transcription != null) {
                sawTranscription = true
                val text = transcription["text"].jsonPrimitiveOrNull()?.contentOrNull.orEmpty().trim()
                if (text.isNotEmpty()) texts += text
                if (language == null) {
                    val code = (transcription["languageCode"] ?: transcription["language_code"])
                        .jsonPrimitiveOrNull()?.contentOrNull
                    if (!code.isNullOrBlank()) language = normalizeLanguageCode(code)
                }
                for (wordElement in transcription["words"].jsonArrayOrNull().orEmpty()) {
                    val word = wordElement.jsonObjectOrNull() ?: continue
                    val spoken = (word["word"] ?: word["text"]).jsonPrimitiveOrNull()?.contentOrNull.orEmpty().trim()
                    if (spoken.isBlank()) continue
                    val start = parseGeminiOffsetMs((word["startOffset"] ?: word["start_offset"]).jsonPrimitiveOrNull()?.contentOrNull)
                    val end = parseGeminiOffsetMs((word["endOffset"] ?: word["end_offset"]).jsonPrimitiveOrNull()?.contentOrNull)
                        .coerceAtLeast(start)
                    words += Word(spoken, start, end)
                }
            } else {
                val text = part["text"].jsonPrimitiveOrNull()?.contentOrNull.orEmpty().trim()
                if (text.isNotEmpty()) texts += text
            }
        }
        if (!sawTranscription && texts.isEmpty()) return null to "no answer"
        val joined = texts.joinToString(" ").replace(Regex("\\s+"), " ").trim()
        if (joined.isNotBlank() && isSpokenJunk(joined)) {
            return Result(language, emptyList(), emptyList()) to null
        }
        if (words.isNotEmpty() && isSpokenJunk(words.joinToString(" ") { it.text })) {
            return Result(language, emptyList(), emptyList()) to null
        }
        if (words.isEmpty() && joined.isBlank()) {
            return Result(language, emptyList(), emptyList()) to null
        }
        val plain = if (words.isEmpty()) listOf(Word(joined, 0L, 0L)) else emptyList()
        return Result(
            language = language,
            words = words.ifEmpty { plain },
            segments = emptyList(),
        ) to null
    }

    /** `"0.100s"`, `"250ms"` or a bare number of seconds, all as milliseconds from the start of the slice. */
    internal fun parseGeminiOffsetMs(raw: String?): Long {
        val text = raw?.trim()?.lowercase(java.util.Locale.ROOT).orEmpty()
        if (text.isEmpty()) return 0L
        val millis = when {
            text.endsWith("ms") -> text.dropLast(2).trim().toDoubleOrNull()
            text.endsWith("s") -> text.dropLast(1).trim().toDoubleOrNull()?.times(1_000.0)
            else -> text.toDoubleOrNull()?.times(1_000.0)
        } ?: return 0L
        return millis.toLong().coerceAtLeast(0L)
    }

    /** The BCP-47 code Gemini Transcribe 1 documents, so a two letter setting still names the right locale. */
    private fun bcp47Language(code: String?): String? {
        val raw = code?.trim()?.lowercase(java.util.Locale.ROOT).orEmpty()
        if (raw.isBlank()) return null
        if (raw.contains('-')) {
            // the region part is written upper case: vi-vn and vi-VN are the same language and must not be sent twice
            val parts = raw.split('-')
            val normalized = listOf(parts.first()) + parts.drop(1).map { it.uppercase(java.util.Locale.ROOT) }
            return normalized.joinToString("-")
        }
        return when (raw) {
            "vi" -> "vi-VN"
            "en" -> "en-US"
            "zh" -> "zh-CN"
            "ja" -> "ja-JP"
            "ko" -> "ko-KR"
            "fr" -> "fr-FR"
            "es" -> "es-ES"
            "pt" -> "pt-BR"
            "de" -> "de-DE"
            "it" -> "it-IT"
            "ru" -> "ru-RU"
            "th" -> "th-TH"
            "id" -> "id-ID"
            "ms" -> "ms-MY"
            "tl" -> "fil-PH"
            "tr" -> "tr-TR"
            "ar" -> "ar-EG"
            "hi" -> "hi-IN"
            "nl" -> "nl-NL"
            "pl" -> "pl-PL"
            "uk" -> "uk-UA"
            "sv" -> "sv-SE"
            else -> raw
        }
    }

    private fun JsonElement?.jsonObjectOrNull(): JsonObject? = this as? JsonObject
    private fun JsonElement?.jsonArrayOrNull(): JsonArray? = this as? JsonArray
    private fun JsonElement?.jsonPrimitiveOrNull(): JsonPrimitive? = this as? JsonPrimitive

    private fun geminiBase(chatUrl: String): String? {
        val trimmed = chatUrl.trim().trimEnd('/')
        if (trimmed.isBlank()) return null
        val cut = trimmed.substringBefore("/openai/", trimmed)
        val base = cut.removeSuffix("/chat/completions").trimEnd('/')
        return base.takeIf { it.startsWith("http") }
    }

    private fun geminiBody(encoded: String, instruction: String, structured: Boolean): RequestBody {
        val parts = JSONArray()
            .put(JSONObject().put("text", instruction))
            .put(
                JSONObject().put(
                    "inline_data",
                    JSONObject().put("mime_type", "audio/wav").put("data", encoded),
                )
            )
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put(
                "generationConfig",
                JSONObject().apply {
                    put("temperature", 0)
                    put("maxOutputTokens", 8192)
                    if (structured) put("responseMimeType", "application/json")
                }
            )
        return body.toString().toRequestBody(JSON)
    }

    /** The text Gemini wrote, or the reason it refused. */
    private fun geminiAnswer(raw: String): Pair<String?, String?> {
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return null to "unreadable answer"
        json.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }?.let {
            return null to it.take(160)
        }
        json.optJSONObject("promptFeedback")?.optString("blockReason")?.takeIf { it.isNotBlank() }?.let {
            return null to "blocked: $it"
        }
        val parts = json.optJSONArray("candidates")
            ?.optJSONObject(0)
            ?.optJSONObject("content")
            ?.optJSONArray("parts")
            ?: return null to "no answer"
        val text = buildString {
            for (index in 0 until parts.length()) {
                append(parts.optJSONObject(index)?.optString("text").orEmpty())
            }
        }.trim()
        return text.ifBlank { null } to null
    }

    private fun parseGemini(raw: String): Result? {
        val text = raw.trim()
        val json = extractJson(text)
        if (json != null) {
            parse(json)?.let { return it }
            // a bare array of words is still usable
            if (json.trimStart().startsWith("[")) {
                parse(JSONObject().put("words", JSONArray(json)).toString())?.let { return it }
            }
        }
        if (text.length < 2 || text.startsWith("{") || text.startsWith("[")) return null
        // a refusal is not a lyric
        if (text.length < 200 && text.contains("cannot", ignoreCase = true)) return null
        return Result(null, listOf(Word(text, 0L, 0L)), emptyList())
    }

    private fun extractJson(raw: String): String? {
        val withoutFence = raw
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val start = withoutFence.indexOf('{')
        val end = withoutFence.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return withoutFence.substring(start, end + 1)
    }

    private class Reply(val body: String?, val error: String?, val retryAfterMs: Long? = null)

    // a cancellable request: stopping the listener by hand aborts the call itself instead of waiting out the timeout
    private suspend fun post(url: String, apiKey: String, body: RequestBody, bearer: Boolean): Reply =
        suspendCancellableCoroutine { cont ->
            val request = runCatching {
                Request.Builder()
                    .url(url)
                    .apply {
                        if (bearer) header("Authorization", "Bearer $apiKey") else header("x-goog-api-key", apiKey)
                    }
                    .post(body)
                    .build()
            }.getOrNull()
            if (request == null) {
                if (cont.isActive) cont.resume(Reply(null, "bad address"))
                return@suspendCancellableCoroutine
            }
            val call = client.newCall(request)
            cont.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    Log.w("SpeechToText", "Transcription failed", e)
                    if (cont.isActive) cont.resume(Reply(null, e.message?.take(160) ?: "network error"))
                }

                override fun onResponse(call: Call, response: Response) {
                    val reply = runCatching {
                        response.use { r ->
                            val text = r.body?.string().orEmpty()
                            if (!r.isSuccessful) {
                                Log.w("SpeechToText", "Transcription failed: ${r.code} ${text.take(300)}")
                                val code = r.code
                                val reason = runCatching { JSONObject(text) }
                                    .getOrNull()
                                    ?.optJSONObject("error")
                                    ?.optString("message")
                                    ?.takeIf { it.isNotBlank() }
                                val retryAfter = parseRetryAfterMs(r.header("retry-after"))
                                // keep the HTTP status: the helpers tell a 429/5xx busy provider from a 401/404 refusal
                                // by it, and the page shows a concrete reason when the quota is spent
                                val detail = reason?.take(220) ?: text.take(160).takeIf { it.isNotBlank() }
                                Reply(
                                    body = null,
                                    error = if (detail != null) "HTTP $code: $detail" else "HTTP $code",
                                    retryAfterMs = retryAfter,
                                )
                            } else {
                                Reply(text, null)
                            }
                        }
                    }.getOrElse { Reply(null, it.message?.take(160) ?: "network error") }
                    if (cont.isActive) cont.resume(reply)
                }
            })
        }

    internal fun parse(raw: String): Result? {
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val segmentArray = json.optJSONArray("segments")
        val hadSegments = segmentArray != null && segmentArray.length() > 0

        // whisper writes something on music and silence too; a segment that is not really sung, or that the model itself
        // is unsure about, is dropped before any word from it can become a lyric line
        val keptSegments = ArrayList<Word>()
        val keptRanges = ArrayList<LongRange>()
        val keptLogprobs = ArrayList<Double>()
        if (segmentArray != null) {
            for (index in 0 until segmentArray.length()) {
                val item = segmentArray.optJSONObject(index) ?: continue
                val text = item.optString("text").trim()
                if (text.isBlank() || !isSungSegment(item, text)) continue
                val start = (seconds(item, "start") * 1_000).toLong().coerceAtLeast(0L)
                val end = (seconds(item, "end") * 1_000).toLong().coerceAtLeast(start)
                keptSegments += Word(text, start, end)
                if (end > start) keptRanges += start..end
                if (item.has("avg_logprob")) keptLogprobs += item.optDouble("avg_logprob", 0.0)
            }
        }
        val confidence = keptLogprobs.takeIf { it.isNotEmpty() }?.average()
        // whisper style APIs report full language names ("vietnamese", "english") as well as codes ("vi"); the
        // caller checks both, so keep one normalized code or the Vietnamese re-hearing fires on every slice
        val language = normalizeLanguageCode(json.optString("language"))
        // an answer that was all music or junk is still a successful answer: nothing was sung in this slice, so the
        // caller moves on to the next one instead of counting it as a provider failure
        val segmentsTotal = segmentArray?.length() ?: 0
        if (hadSegments && keptSegments.isEmpty()) {
            return Result(language, emptyList(), emptyList(), segmentsTotal = segmentsTotal)
        }

        var words = json.optJSONArray("words").toWords("word")
        if (words.isEmpty() && segmentArray != null) {
            // some providers put the word timings inside each segment instead of the top level
            val nested = ArrayList<Word>()
            for (index in 0 until segmentArray.length()) {
                val item = segmentArray.optJSONObject(index) ?: continue
                nested += item.optJSONArray("words").toWords("word")
            }
            if (nested.isNotEmpty()) words = nested
        }
        if (keptRanges.isNotEmpty()) {
            // a word outside every kept segment belonged to a dropped one
            words = words.filter { word ->
                keptRanges.any { word.startMs in (it.first - 300L)..(it.last + 300L) }
            }
        }

        val text = json.optString("text").trim()
        if (!hadSegments && text.isNotBlank() && isSpokenJunk(text)) {
            return Result(language, emptyList(), emptyList(), segmentsTotal = segmentsTotal)
        }
        if (!hadSegments && words.isNotEmpty() && isSpokenJunk(words.joinToString(" ") { it.text })) {
            return Result(language, emptyList(), emptyList(), segmentsTotal = segmentsTotal)
        }
        if (words.isEmpty() && keptSegments.isEmpty() && text.isBlank()) {
            return Result(language, emptyList(), emptyList(), segmentsTotal = segmentsTotal)
        }
        // a model that only answered with a wall of text still gives the caller something to time locally
        val plain = if (words.isEmpty() && keptSegments.isEmpty() && text.isNotBlank()) {
            listOf(Word(text, 0L, 0L))
        } else {
            emptyList()
        }
        return Result(
            language = language,
            words = words.ifEmpty { plain },
            segments = keptSegments,
            avgLogprob = confidence,
            segmentsTotal = segmentsTotal,
        )
    }

    /**
     * Whether a whisper segment is worth keeping as a lyric.
     *
     * On instrumental stretches and silence whisper does not stay quiet: it repeats phrases it saw in its training data,
     * which is why a Vietnamese remix can "sing" a request to subscribe to a channel that has nothing to do with the
     * song. The known phrases are dropped by text, and a segment the model was unsure about is dropped by its own
     * confidence numbers.
     */
    private fun isSungSegment(item: JSONObject, text: String): Boolean {
        if (isSpokenJunk(text)) return false
        val noSpeech = item.optDouble("no_speech_prob", -1.0)
        val logprob = item.optDouble("avg_logprob", 0.0)
        // sung words are harder to hear than speech, so only a segment that is both clearly "not speech" and very
        // unsure is dropped; music alone often looks like no-speech while the words in it are still right
        if (noSpeech >= 0.85 && logprob <= -0.8) return false
        if (item.has("avg_logprob") && logprob <= -1.4) return false
        // a looping hallucination repeats itself; a normal chorus line repeated a few times must not be dropped
        if (item.has("compression_ratio") && item.optDouble("compression_ratio", 0.0) >= 3.0 && logprob <= -0.7) return false
        return true
    }

    private fun isSpokenJunk(text: String): Boolean {
        if (text.isBlank()) return false
        return SpokenJunk.any { it.containsMatchIn(text) }
    }

    private val SpokenJunk = listOf(
        Regex("""hãy\s+subscribe""", RegexOption.IGNORE_CASE),
        Regex("""subscribe\s+(cho\s+)?kênh""", RegexOption.IGNORE_CASE),
        Regex("""để\s+không\s+bỏ\s+lỡ""", RegexOption.IGNORE_CASE),
        Regex("""ghiền\s+mì\s+gõ""", RegexOption.IGNORE_CASE),
        Regex("""đăng\s+k[ýi]\s+kênh""", RegexOption.IGNORE_CASE),
        Regex("""bấm\s+chuông""", RegexOption.IGNORE_CASE),
        Regex("""like\s+và\s+(share|subscribe)""", RegexOption.IGNORE_CASE),
        Regex("""cảm\s+ơn\s+(các\s+)?bạn\s+đã\s+xem""", RegexOption.IGNORE_CASE),
        Regex("""hẹn\s+gặp\s+lại""", RegexOption.IGNORE_CASE),
        Regex("""video\s+tiếp\s+theo""", RegexOption.IGNORE_CASE),
        Regex("""ủng\s+hộ\s+kênh""", RegexOption.IGNORE_CASE),
        Regex("""vietsub""", RegexOption.IGNORE_CASE),
        Regex("""phụ\s+đề\s+(được|bởi)""", RegexOption.IGNORE_CASE),
        Regex("""subscribe\s+to\s+(my|the|our)\s+channel""", RegexOption.IGNORE_CASE),
        Regex("""thanks?\s+for\s+watching""", RegexOption.IGNORE_CASE),
    )

    private fun JSONArray?.toWords(key: String): List<Word> {
        val array = this ?: return emptyList()
        val list = ArrayList<Word>(array.length())
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val text = item.optString(key)
                .ifBlank { item.optString("text") }
                .ifBlank { item.optString("word") }
                .ifBlank { item.optString("w") }
                .trim()
            if (text.isBlank()) continue
            val start = (seconds(item, "start") * 1_000).toLong().coerceAtLeast(0L)
            val end = (seconds(item, "end") * 1_000).toLong().coerceAtLeast(start)
            list += Word(text, start, end)
        }
        return list
    }

    // gemini sometimes writes times as "mm:ss.xx" instead of a number
    private fun seconds(item: JSONObject, key: String): Double {
        val raw = item.opt(key) ?: return 0.0
        if (raw is Number) return raw.toDouble()
        val text = raw.toString().trim()
        text.toDoubleOrNull()?.let { return it }
        val parts = text.split(':')
        if (parts.size == 2) {
            val minutes = parts[0].toDoubleOrNull() ?: return 0.0
            val seconds = parts[1].replace(',', '.').toDoubleOrNull() ?: return 0.0
            return minutes * 60 + seconds
        }
        return 0.0
    }

    private const val OpenRouterHost = "openrouter.ai"
    private const val GeminiHost = "generativelanguage.googleapis.com"
}


// ISO-639-1 codes for the full language names whisper style endpoints return ("vietnamese", "english", ...) and the
// codes themselves; region suffixes are dropped so "vi-VN" and "Vietnamese" both become "vi".
internal fun normalizeLanguageCode(raw: String?): String? {
    val text = raw?.trim()?.lowercase(java.util.Locale.ROOT)?.takeIf { it.isNotBlank() && it != "null" } ?: return null
    val base = text.substringBefore('-').substringBefore('_').trim()
    if (base.length == 2 || base.length == 3) return base
    return LanguageNameCodes[base] ?: base
}

private val LanguageNameCodes = mapOf(
    "vietnamese" to "vi", "tiếng việt" to "vi", "viet" to "vi",
    "english" to "en", "chinese" to "zh", "mandarin" to "zh", "cantonese" to "yue",
    "japanese" to "ja", "korean" to "ko", "french" to "fr", "spanish" to "es",
    "portuguese" to "pt", "german" to "de", "italian" to "it", "russian" to "ru",
    "thai" to "th", "indonesian" to "id", "malay" to "ms", "tagalog" to "tl",
    "filipino" to "tl", "turkish" to "tr", "arabic" to "ar", "hindi" to "hi",
    "dutch" to "nl", "polish" to "pl", "ukrainian" to "uk", "swedish" to "sv",
)

internal const val MaxTranscribeRounds = 5
internal const val MaxTranscribeWaitMs = 90_000L
internal const val MaxTranscribeTotalWaitMs = 120_000L

// retry-after is sent by Groq as seconds on 429; accept a numeric value or an HTTP date as well
internal fun parseRetryAfterMs(value: String?, nowMs: Long = System.currentTimeMillis()): Long? {
    val text = value?.trim().orEmpty()
    if (text.isEmpty()) return null
    text.toLongOrNull()?.let { seconds -> if (seconds >= 0) return seconds * 1_000L }
    text.toDoubleOrNull()?.let { seconds -> if (seconds >= 0) return (seconds * 1_000).toLong() }
    return runCatching {
        val fmt = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US)
        fmt.timeZone = java.util.TimeZone.getTimeZone("GMT")
        val at = fmt.parse(text)?.time ?: return@runCatching null
        (at - nowMs).coerceAtLeast(0L)
    }.getOrNull()
}

private val TryAgainDuration = Regex(
    """try again in\s+(\d+(?:\.\d+)?\s*(?:ms|h|m|s)(?:\s*\d+(?:\.\d+)?\s*(?:ms|h|m|s))*)""",
    RegexOption.IGNORE_CASE,
)
private val TryAgainPart = Regex("""(\d+(?:\.\d+)?)\s*(ms|h|m|s)""", RegexOption.IGNORE_CASE)

// Groq's 429 body says e.g. "Please try again in 6.5s", "in 1m2.5s" or "in 500ms"
internal fun parseTryAgainMs(error: String?): Long? {
    val match = TryAgainDuration.find(error.orEmpty()) ?: return null
    val token = match.groupValues[1]
    var total = 0.0
    var found = false
    for (part in TryAgainPart.findAll(token)) {
        val amount = part.groupValues[1].toDoubleOrNull() ?: continue
        val factor = when (part.groupValues[2].lowercase(java.util.Locale.ROOT)) {
            "h" -> 3_600_000.0
            "m" -> 60_000.0
            "s" -> 1_000.0
            "ms" -> 1.0
            else -> 0.0
        }
        if (factor > 0) {
            total += amount * factor
            found = true
        }
    }
    return if (found) total.toLong().takeIf { it > 0 } else null
}

// only the status prefix built by post counts: a token count such as "Requested 401" inside a 429 body is not a 401
private val HttpBusyCode = Regex("""\bhttp\s+(?:429|5\d\d)\b""")
private val HttpRefusalCode = Regex("""\bhttp\s+(?:401|403|404)\b""")
private val QuotaAbbreviations = Regex("""\b(?:tpd|rpd|ash|asd)\b""")

// the provider was busy (rate limit or a service fault), not refusing the request itself
internal fun isBusyError(error: String?): Boolean {
    val text = error.orEmpty().lowercase(java.util.Locale.ROOT)
    return HttpBusyCode.containsMatchIn(text) || text.contains("rate") || text.contains("quota") ||
        text.contains("exhaust") || text.contains("timeout") || text.contains("timed out") ||
        text.contains("network") || text.contains("connection") || text.contains("overload") ||
        text.contains("server error") || text.contains("service unavailable") ||
        text.contains("bad gateway") || text.contains("try again")
}

// the provider refused the key or model itself: retrying or another shape would fail the same way
internal fun isPermanentProviderError(error: String?): Boolean {
    val text = error.orEmpty().lowercase(java.util.Locale.ROOT)
    return HttpRefusalCode.containsMatchIn(text) || text.contains("invalid api key") ||
        text.contains("api key not valid") || text.contains("incorrect api key") ||
        text.contains("model_not_found") || text.contains("model not found") ||
        text.contains("does not exist") || text.contains("permission") || text.contains("blocked")
}

// a per-day request/token cap or per-hour audio cap does not clear in the few seconds a slice can wait for; the
// listener must report it instead of spinning and saving the few slices heard before the cap
internal fun isLongQuotaError(error: String?): Boolean {
    val text = error.orEmpty().lowercase(java.util.Locale.ROOT)
    return text.contains("per day") || text.contains("per hour") || text.contains("daily") ||
        QuotaAbbreviations.containsMatchIn(text) || text.contains("audio seconds") ||
        text.contains("billing") || text.contains("insufficient_quota") ||
        text.contains("exceeded your current quota") || text.contains("quota exceeded") ||
        text.contains("quota exhausted") || text.contains("exhausted your")
}

/** How long to wait before sending a failed transcription slice again, or null when waiting cannot fix it. */
internal fun transcribeRetryDelayMs(error: String?, retryAfterMs: Long?, round: Int): Long? {
    if (error.isNullOrBlank()) return null
    if (isPermanentProviderError(error) || isLongQuotaError(error)) return null
    if (!isBusyError(error)) return null
    val suggested = retryAfterMs?.takeIf { it > 0 } ?: parseTryAgainMs(error)
    val backoff = (1_500L shl round.coerceIn(0, 5)).coerceAtMost(30_000L)
    val wait = (suggested ?: backoff).coerceAtLeast(250L)
    return wait.takeIf { it <= MaxTranscribeWaitMs }
}
