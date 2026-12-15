// SpeechToText.kt

package com.mochyy.mochymusic.api

import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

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
        else -> "whisper-1"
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
    ): Result? = withContext(Dispatchers.IO) {
        val url = endpoint.toHttpUrlOrNull() ?: return@withContext null
        if (!TranslationProviders.allowsUrl(url)) return@withContext null
        if (audio.isEmpty() || model.isBlank()) return@withContext null

        val encoded = Base64.encodeToString(audio, Base64.NO_WRAP)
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
        for (requestBody in attempts) {
            val answer = post(url.toString(), apiKey, requestBody) ?: continue
            parse(answer)?.let { return@withContext it }
        }
        null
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

    private fun post(url: String, apiKey: String, body: RequestBody): String? = runCatching {
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $apiKey")
            .post(body)
            .build()
        client.newCall(request).execute().use { response ->
            val text = response.body.string()
            if (!response.isSuccessful) {
                Log.w("SpeechToText", "Transcription failed: ${response.code} ${text.take(300)}")
                null
            } else {
                text
            }
        }
    }.onFailure { Log.w("SpeechToText", "Transcription failed", it) }.getOrNull()

    private fun parse(raw: String): Result? {
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val words = json.optJSONArray("words").toWords("word")
        val segments = json.optJSONArray("segments").toWords("text")
        val text = json.optString("text").trim()
        if (words.isEmpty() && segments.isEmpty() && text.isBlank()) return null
        // a model that only answered with a wall of text still gives the caller something to time locally
        val plain = if (words.isEmpty() && segments.isEmpty() && text.isNotBlank()) {
            listOf(Word(text, 0L, 0L))
        } else {
            emptyList()
        }
        return Result(
            language = json.optString("language").takeIf { it.isNotBlank() && it != "null" },
            words = words.ifEmpty { plain },
            segments = segments,
        )
    }

    private fun JSONArray?.toWords(key: String): List<Word> {
        val array = this ?: return emptyList()
        val list = ArrayList<Word>(array.length())
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val text = item.optString(key).ifBlank { item.optString("text") }.trim()
            if (text.isBlank()) continue
            val start = (item.optDouble("start", 0.0) * 1_000).toLong().coerceAtLeast(0L)
            val end = (item.optDouble("end", 0.0) * 1_000).toLong().coerceAtLeast(start)
            list += Word(text, start, end)
        }
        return list
    }

    private const val OpenRouterHost = "openrouter.ai"
}
