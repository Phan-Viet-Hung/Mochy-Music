package com.mochyy.mochymusic.lyrics

import com.mochyy.mochymusic.api.SpeechToText
import com.mochyy.mochymusic.constants.AiFallbackGroqKey
import com.mochyy.mochymusic.importer.transfer.TransferArchive
import com.mochyy.mochymusic.utils.SecretPreferences
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiTranscribeTest {
    // ---- Gemini Transcribe 1 is the default listening model and uses its own request/response shape ----

    @Test
    fun geminiDefaultsToTranscribeModel() {
        assertEquals("gemini-transcribe-1", SpeechToText.defaultModel("Gemini"))
        assertEquals("gemini-transcribe-1", SpeechToText.modelFor("Gemini", ""))
        assertEquals("gemini-transcribe-1", SpeechToText.modelFor("Gemini", "whisper-large-v3"))

        assertTrue(SpeechToText.isGeminiTranscribeModel("gemini-transcribe-1"))
        assertTrue(SpeechToText.isGeminiTranscribeModel("models/gemini-3.5-transcribe"))
        assertFalse(SpeechToText.isGeminiTranscribeModel("gemini-2.5-flash"))
    }

    @Test
    fun geminiTranscribeBodyAsksForWordTimestampsAndLanguageHints() {
        val body = Json.parseToJsonElement(SpeechToText.geminiTranscribeBody("QUJD", "wav", emptyList())).jsonObject
        val part = body["contents"]!!.jsonArray[0].jsonObject["parts"]!!.jsonArray[0].jsonObject
        val inline = part["inline_data"]!!.jsonObject
        assertEquals("audio/wav", inline["mime_type"]!!.jsonPrimitive.content)
        assertEquals("QUJD", inline["data"]!!.jsonPrimitive.content)
        assertNull(part["text"])

        val config = body["generationConfig"]!!.jsonObject["audioTranscriptionConfig"]!!.jsonObject
        assertTrue(config["wordTimestamp"]!!.jsonPrimitive.boolean)
        assertFalse(config.containsKey("languageCodes"))

        val hinted = Json.parseToJsonElement(SpeechToText.geminiTranscribeBody("QUJD", "wav", listOf("vi"))).jsonObject
        val hintedConfig = hinted["generationConfig"]!!.jsonObject["audioTranscriptionConfig"]!!.jsonObject
        assertEquals("vi-VN", hintedConfig["languageCodes"]!!.jsonArray[0].jsonPrimitive.content)

        val explicit = Json.parseToJsonElement(SpeechToText.geminiTranscribeBody("QUJD", "wav", listOf("en-GB"))).jsonObject
        val explicitConfig = explicit["generationConfig"]!!.jsonObject["audioTranscriptionConfig"]!!.jsonObject
        assertEquals("en-GB", explicitConfig["languageCodes"]!!.jsonArray[0].jsonPrimitive.content)

        val multi = Json.parseToJsonElement(
            SpeechToText.geminiTranscribeBody("QUJD", "wav", listOf("vi", "en", "zh", "vi-VN", "ja"))
        ).jsonObject
        val multiCodes = multi["generationConfig"]!!.jsonObject["audioTranscriptionConfig"]!!
            .jsonObject["languageCodes"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("vi-VN", "en-US", "zh-CN", "ja-JP"), multiCodes)
    }

    @Test
    fun readsGeminiTranscribeWordOffsetsAndText() {
        val raw = """
            {
              "candidates": [{
                "content": {
                  "parts": [{
                    "audioTranscription": {
                      "text": "Hello world",
                      "speakerLabel": "spk:0",
                      "languageCode": "en",
                      "words": [
                        {"word": "Hello", "startOffset": "0.100s", "endOffset": "0.400s"},
                        {"word": "world", "startOffset": "0.500s", "endOffset": "0.800s"}
                      ]
                    }
                  }],
                  "role": "model"
                },
                "finishReason": "STOP"
              }]
            }
        """.trimIndent()

        val (result, error) = SpeechToText.parseGeminiTranscribeResponse(raw)
        assertNull(error)
        assertNotNull(result)
        assertEquals("en", result!!.language)
        assertEquals(listOf("Hello", "world"), result.words.map { it.text })
        assertEquals(listOf(100L, 500L), result.words.map { it.startMs })
        assertEquals(listOf(400L, 800L), result.words.map { it.endMs })
        assertTrue(result.segments.isEmpty())
        assertTrue(result.words.all { it.endMs >= it.startMs })
    }

    @Test
    fun mergesGeminiTranscribePartsAndFallsBackToPlainText() {
        val multi = """
            {"candidates":[{"content":{"parts":[
              {"audioTranscription":{"text":"xin chào","languageCode":"vi-VN","words":[
                {"word":"xin","startOffset":"0.000s","endOffset":"0.200s"},
                {"word":"chào","startOffset":"0.200s","endOffset":"0.450s"}
              ]}},
              {"audioTranscription":{"languageCode":"vi-VN","words":[
                {"word":"bạn","startOffset":"0.500s","endOffset":"0.700s"}
              ]}}
            ]}}]}
        """.trimIndent()
        val (merged, mergeError) = SpeechToText.parseGeminiTranscribeResponse(multi)
        assertNull(mergeError)
        assertEquals("vi", merged!!.language)
        assertEquals(listOf("xin", "chào", "bạn"), merged.words.map { it.text })
        assertEquals(listOf(0L, 200L, 500L), merged.words.map { it.startMs })
        assertEquals(listOf(200L, 450L, 700L), merged.words.map { it.endMs })

        val plain = """
            {"candidates":[{"content":{"parts":[{"audioTranscription":{"text":"xin chào bạn","languageCode":"vi-VN"}}]}}]}
        """.trimIndent()
        val (spoken, spokenError) = SpeechToText.parseGeminiTranscribeResponse(plain)
        assertNull(spokenError)
        assertEquals("vi", spoken!!.language)
        assertEquals("xin chào bạn", spoken.words.joinToString(" ") { it.text })
        assertTrue(spoken.words.all { it.startMs == 0L && it.endMs == 0L })
    }

    @Test
    fun reportsGeminiTranscribeErrorsAndAcceptsSilentSlices() {
        val (quota, quotaError) = SpeechToText.parseGeminiTranscribeResponse(
            """{"error":{"code":429,"message":"Quota exceeded for quota metric GenerateContent requests per day","status":"RESOURCE_EXHAUSTED"}}"""
        )
        assertNull(quota)
        assertTrue(quotaError!!.contains("Quota exceeded"))

        val (blocked, blockedError) = SpeechToText.parseGeminiTranscribeResponse("""{"promptFeedback":{"blockReason":"SAFETY"}}""")
        assertNull(blocked)
        assertTrue(blockedError!!.contains("SAFETY"))

        val (noAnswer, noAnswerError) = SpeechToText.parseGeminiTranscribeResponse("""{"candidates":[]}""")
        assertNull(noAnswer)
        assertNotNull(noAnswerError)

        val (garbage, garbageError) = SpeechToText.parseGeminiTranscribeResponse("<html>not json</html>")
        assertNull(garbage)
        assertNotNull(garbageError)

        val (silent, silentError) = SpeechToText.parseGeminiTranscribeResponse(
            """{"candidates":[{"content":{"parts":[{"audioTranscription":{"text":"","languageCode":"vi-VN"}}]}}]}"""
        )
        assertNull(silentError)
        assertNotNull(silent)
        assertTrue(silent!!.words.isEmpty())
        assertTrue(silent.segments.isEmpty())
    }

    @Test
    fun parsesGeminiTranscribeOffsets() {
        assertEquals(100L, SpeechToText.parseGeminiOffsetMs("0.100s"))
        assertEquals(800L, SpeechToText.parseGeminiOffsetMs("0.800s"))
        assertEquals(1_500L, SpeechToText.parseGeminiOffsetMs("1.5s"))
        assertEquals(250L, SpeechToText.parseGeminiOffsetMs("250ms"))
        assertEquals(500L, SpeechToText.parseGeminiOffsetMs("0.5"))
        assertEquals(0L, SpeechToText.parseGeminiOffsetMs(""))
        assertEquals(0L, SpeechToText.parseGeminiOffsetMs(null))
    }

    // ---- Groq fallback: only for Gemini, only with its own saved key, and only when Gemini did not answer ----

    @Test
    fun geminiFallbackUsesGroqWhenKeyIsSaved() {
        val fallback = SpeechToText.fallbackFor("Gemini", "  gsk_abc  ")
        assertNotNull(fallback)
        assertEquals("Groq", fallback!!.provider)
        assertEquals("gsk_abc", fallback.apiKey)
        assertEquals("whisper-large-v3", fallback.model)
        assertEquals("https://api.groq.com/openai/v1/audio/transcriptions", fallback.endpoint)

        assertNull(SpeechToText.fallbackFor("Gemini", "   "))
        assertNull(SpeechToText.fallbackFor("Groq", "gsk_abc"))
        assertNull(SpeechToText.fallbackFor("OpenRouter", "gsk_abc"))
    }

    @Test
    fun fallbackKeyIsSealedAndLeftOutOfBackups() {
        assertTrue(AiFallbackGroqKey in SecretPreferences.SecretKeys)
        assertTrue(AiFallbackGroqKey.name in TransferArchive.LoginKeys)
    }

    @Test
    fun fallbackAnswersWhenPrimaryFailsAndKeepsPrimaryWhenItWorks() = runBlocking {
        val fallback = SpeechToText.Fallback(
            provider = "Groq",
            endpoint = "https://api.groq.com/openai/v1/audio/transcriptions",
            apiKey = "gsk_abc",
            model = "whisper-large-v3",
        )
        val first = SpeechToText.Result(null, listOf(SpeechToText.Word("xin", 0L, 100L)), emptyList())
        val second = SpeechToText.Result(null, listOf(SpeechToText.Word("chào", 100L, 200L)), emptyList())

        var secondaryCalled = false
        val primaryWorked = SpeechToText.transcribeWithFallback(
            fallback = fallback,
            primary = { SpeechToText.Outcome(first, null) },
            secondary = {
                secondaryCalled = true
                SpeechToText.Outcome(second, null)
            },
        )
        assertSame(first, primaryWorked.result)
        assertNull(primaryWorked.error)
        assertFalse(secondaryCalled)

        val quota = SpeechToText.Outcome(null, "HTTP 429: Quota exceeded for quota metric per day")
        val viaFallback = SpeechToText.transcribeWithFallback(
            fallback = fallback,
            primary = { quota },
            secondary = { SpeechToText.Outcome(second, null) },
        )
        assertSame(second, viaFallback.result)
        assertNull(viaFallback.error)

        val bothFailed = SpeechToText.transcribeWithFallback(
            fallback = fallback,
            primary = { quota },
            secondary = { SpeechToText.Outcome(null, "HTTP 401: Invalid API Key") },
        )
        assertNull(bothFailed.result)
        assertTrue(bothFailed.error!!.contains("Quota exceeded"))
        assertTrue(bothFailed.error!!.contains("Invalid API Key"))

        // a quiet slice is a successful answer, not a provider failure: it must not spend a Groq call
        val silent = SpeechToText.Result(null, emptyList(), emptyList())
        var quietFallbackCalled = false
        val quiet = SpeechToText.transcribeWithFallback(
            fallback = fallback,
            primary = { SpeechToText.Outcome(silent, null) },
            secondary = {
                quietFallbackCalled = true
                SpeechToText.Outcome(second, null)
            },
        )
        assertSame(silent, quiet.result)
        assertFalse(quietFallbackCalled)

        val noFallback = SpeechToText.transcribeWithFallback(
            fallback = null,
            primary = { quota },
            secondary = { error("must not be called without a fallback") },
        )
        assertNull(noFallback.result)
        assertEquals(quota.error, noFallback.error)
    }
}
