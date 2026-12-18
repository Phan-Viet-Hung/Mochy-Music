// SpeechToText.kt

package com.mochyy.mochymusic.api

import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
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
    val listeningProviders = listOf("OpenRouter", "OpenAI", "Gemini", "Groq", "Mistral", "Custom")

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
        // gemini has no /audio/transcriptions endpoint; it hears through generateContent with the audio inline
        "Gemini" -> "gemini-2.5-flash"
        else -> "whisper-1"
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

    /** The same call, keeping the provider's own error so the lyrics page can show why nothing was heard. */
    suspend fun transcribeOutcome(
        audio: ByteArray,
        format: String,
        endpoint: String,
        apiKey: String,
        model: String,
        prompt: String? = null,
        language: String? = null,
    ): Outcome = withContext(Dispatchers.IO) {
        val url = endpoint.toHttpUrlOrNull() ?: return@withContext Outcome(null, "bad address")
        if (!TranslationProviders.allowsUrl(url)) return@withContext Outcome(null, "blocked address")
        if (audio.isEmpty() || model.isBlank()) return@withContext Outcome(null, "empty request")

        val encoded = Base64.encodeToString(audio, Base64.NO_WRAP)
        if (url.host.endsWith(GeminiHost)) {
            return@withContext gemini(encoded, apiKey, model, endpoint, prompt, language)
        }

        // OpenRouter reads the base64 json shape, the OpenAI compatible providers read a form upload; the shape the
        // address is known for goes first and the other one after it, then without word times in case that is what
        // the model objects to
        val jsonAttempts = listOf(true, false).map { words ->
            body(encoded, format, model, prompt, language, words).toRequestBody(JSON)
        }
        val formAttempts = listOf(true, false).map { words ->
            multipart(audio, format, model, prompt, language, words)
        }
        val attempts = if (url.host.endsWith(OpenRouterHost)) jsonAttempts + formAttempts else formAttempts + jsonAttempts
        var error: String? = null
        // a free tier answers 429 or 502 under load: the slice is waited out and sent again instead of being lost
        var round = 0
        while (round < 3) {
            for (requestBody in attempts) {
                val reply = post(url.toString(), apiKey, requestBody, bearer = true)
                if (reply.body == null) {
                    error = reply.error ?: error
                    // another request shape cannot fix a rate limit or a rejected key, so stop wasting calls
                    if (isBusy(reply.error) || isRejected(reply.error)) break
                    continue
                }
                parse(reply.body)?.let { return@withContext Outcome(it, null) }
                error = "unreadable answer"
            }
            if (round >= 2 || !isBusy(error) || isThrottled(error)) break
            delay(2_000L shl round)
            round++
        }
        Outcome(null, error ?: "no answer")
    }

    // the provider was busy (rate limit or a service fault), not refusing the request itself
    private fun isBusy(error: String?): Boolean {
        val text = error.orEmpty().lowercase(java.util.Locale.ROOT)
        return text.contains("429") || text.contains("rate") || text.contains("quota") ||
            text.contains("exhaust") || text.contains("http 5") || text.contains("500") ||
            text.contains("502") || text.contains("503") || text.contains("504") ||
            text.contains("timeout") || text.contains("timed out") || text.contains("network") ||
            text.contains("connection") || text.contains("overload") || text.contains("server error") ||
            text.contains("service unavailable") || text.contains("bad gateway") || text.contains("try again")
    }

    // a rate limit or used up daily quota will not clear in the next few seconds; report it instead of asking again
    private fun isThrottled(error: String?): Boolean {
        val text = error.orEmpty().lowercase(java.util.Locale.ROOT)
        return text.contains("rate limit") || text.contains("rate_limit") || text.contains("429") ||
            text.contains("quota") || text.contains("requests per day") || text.contains("rpd")
    }

    // the provider refused the key or model itself: retrying or another shape would fail the same way
    private fun isRejected(error: String?): Boolean {
        val text = error.orEmpty().lowercase(java.util.Locale.ROOT)
        return text.contains("401") || text.contains("403") || text.contains("404") ||
            text.contains("invalid api key") || text.contains("api key not valid") ||
            text.contains("model_not_found") || text.contains("model not found") ||
            text.contains("permission") || text.contains("blocked")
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
        language: String?,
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
            if (!language.isNullOrBlank()) appendLine("- The words being sung are mainly in language: $language.")
            if (!prompt.isNullOrBlank()) append("Title and artist hint: ").append(prompt.take(220))
        }

        // the structured flag is dropped on the retry: a model that rejects responseMimeType still hears the audio
        var error: String? = null
        var round = 0
        while (round < 3) {
            for (structured in listOf(true, false)) {
                val reply = post(url, apiKey, geminiBody(encoded, instruction, structured), bearer = false)
                if (reply.body == null) {
                    error = reply.error ?: error
                    if (isBusy(reply.error) || isRejected(reply.error)) break
                    continue
                }
                val answer = geminiAnswer(reply.body)
                if (answer.second != null) {
                    error = answer.second
                    if (isBusy(answer.second) || isRejected(answer.second)) break
                    continue
                }
                answer.first?.let { parseGemini(it) }?.let { return Outcome(it, null) }
                error = "unreadable answer"
            }
            if (round >= 2 || !isBusy(error) || isThrottled(error)) break
            delay(2_000L shl round)
            round++
        }
        return Outcome(null, error ?: "no answer")
    }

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

    private class Reply(val body: String?, val error: String?)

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
                    if (cont.isActive) cont.resume(Reply(null, e.message?.take(120) ?: "network error"))
                }

                override fun onResponse(call: Call, response: Response) {
                    val reply = runCatching {
                        response.use { r ->
                            val text = r.body?.string().orEmpty()
                            if (!r.isSuccessful) {
                                Log.w("SpeechToText", "Transcription failed: ${r.code} ${text.take(300)}")
                                val reason = runCatching { JSONObject(text) }
                                    .getOrNull()
                                    ?.optJSONObject("error")
                                    ?.optString("message")
                                    ?.takeIf { it.isNotBlank() }
                                Reply(null, reason?.take(120) ?: "HTTP ${r.code}")
                            } else {
                                Reply(text, null)
                            }
                        }
                    }.getOrElse { Reply(null, it.message?.take(120) ?: "network error") }
                    if (cont.isActive) cont.resume(reply)
                }
            })
        }

    private fun parse(raw: String): Result? {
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
        val language = json.optString("language").takeIf { it.isNotBlank() && it != "null" }
        // an answer that was all music or junk is still a successful answer: nothing was sung in this slice, so the
        // caller moves on to the next one instead of counting it as a provider failure
        val segmentsTotal = segmentArray?.length() ?: 0
        if (hadSegments && keptSegments.isEmpty()) {
            return Result(language, emptyList(), emptyList(), segmentsTotal = segmentsTotal)
        }

        var words = json.optJSONArray("words").toWords("word")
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
