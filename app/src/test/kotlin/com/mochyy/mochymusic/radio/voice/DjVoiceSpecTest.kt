package com.mochyy.mochymusic.radio.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DjVoiceSpecTest {
    @Test
    fun `every engine id round trips and unknown falls back to android`() {
        for (engine in DjVoiceEngine.entries) {
            assertEquals(engine, DjVoiceEngine.fromId(engine.id))
        }
        assertEquals(DjVoiceEngine.ANDROID, DjVoiceEngine.fromId(null))
        assertEquals(DjVoiceEngine.ANDROID, DjVoiceEngine.fromId("nope"))
    }

    @Test
    fun `every style id round trips and unknown falls back to warm`() {
        for (style in DjVoiceStyle.entries) {
            assertEquals(style, DjVoiceStyle.fromId(style.id))
        }
        assertEquals(DjVoiceStyle.WARM, DjVoiceStyle.fromId("nope"))
        assertEquals(8, DjVoiceStyle.entries.size)
    }

    @Test
    fun `android is always usable and remote engines report exactly what is missing`() {
        assertTrue(DjSpeechSettings(engine = DjVoiceEngine.ANDROID).isUsable)
        assertNull(DjSpeechSettings(engine = DjVoiceEngine.ANDROID).missingReason())

        val noKey = DjSpeechSettings(engine = DjVoiceEngine.OPENAI)
        assertTrue(noKey.missingReason()!!.contains("API key"))

        val okOpenAi = noKey.copy(apiKey = "sk-test")
        assertTrue(okOpenAi.isUsable)

        val noRegion = DjSpeechSettings(engine = DjVoiceEngine.AZURE, apiKey = "k")
        assertTrue(noRegion.missingReason()!!.contains("region"))
        assertTrue(noRegion.copy(region = "southeastasia").isUsable)

        val noUrl = DjSpeechSettings(engine = DjVoiceEngine.CUSTOM)
        assertTrue(noUrl.missingReason()!!.contains("endpoint"))
        // custom endpoint needs a voice but not a key
        assertTrue(noUrl.copy(baseUrl = "https://example.com/v1").missingReason()!!.contains("voice"))
        assertTrue(
            noUrl.copy(baseUrl = "https://example.com/v1", voiceId = "my-voice").isUsable,
        )

        val geminiNoModel = DjSpeechSettings(
            engine = DjVoiceEngine.GEMINI,
            apiKey = "k",
            model = " ",
        )
        // defaultModel fills the blank field, so it stays usable
        assertTrue(geminiNoModel.isUsable)
    }

    @Test
    fun `resolved voice and model fall back to engine defaults`() {
        val gemini = DjSpeechSettings(engine = DjVoiceEngine.GEMINI, voiceId = "  ", model = "")
        assertEquals("Kore", gemini.resolvedVoiceId)
        assertEquals("gemini-2.5-flash-preview-tts", gemini.resolvedModel)

        val chosen = gemini.copy(voiceId = " Puck ", model = " gemini-x ")
        assertEquals("Puck", chosen.resolvedVoiceId)
        assertEquals("gemini-x", chosen.resolvedModel)
    }

    @Test
    fun `intensity fraction clamps out of range values`() {
        assertEquals(0f, DjSpeechSettings(intensity = -20).intensityFraction, 0f)
        assertEquals(1f, DjSpeechSettings(intensity = 200).intensityFraction, 0f)
        assertEquals(0.7f, DjSpeechSettings(intensity = 70).intensityFraction, 1e-6f)
    }

    @Test
    fun `display label shows voice name when known and falls back to engine label`() {
        assertEquals("Android TTS", DjSpeechSettings(engine = DjVoiceEngine.ANDROID).displayLabel())
        assertEquals(
            "Google Gemini · Kore",
            DjSpeechSettings(engine = DjVoiceEngine.GEMINI).displayLabel(),
        )
        assertEquals(
            "ElevenLabs · Rachel",
            DjSpeechSettings(engine = DjVoiceEngine.ELEVENLABS, voiceId = "21m00Tcm4TlvDq8ikWAM").displayLabel(),
        )
        assertEquals(
            "Custom endpoint · clone-42",
            DjSpeechSettings(engine = DjVoiceEngine.CUSTOM, voiceId = "clone-42").displayLabel(),
        )
        // android ignores voice id and always shows the engine name
        assertEquals(
            "Android TTS",
            DjSpeechSettings(engine = DjVoiceEngine.ANDROID, voiceId = "whatever").displayLabel(),
        )
    }

    @Test
    fun `style prompt becomes neutral near zero and more emphatic with intensity`() {
        val zero = djStylePrompt(DjVoiceStyle.ENERGETIC, 0)
        assertTrue(zero.contains("tự nhiên"))

        val low = djStylePrompt(DjVoiceStyle.ENERGETIC, 20)
        assertTrue(low.contains("nhẹ nhàng"))
        assertTrue(low.contains(DjVoiceStyle.ENERGETIC.prompt))
        assertTrue(low.contains("20%"))

        val high = djStylePrompt(DjVoiceStyle.ENERGETIC, 100)
        assertTrue(high.contains("đậm"))
        assertTrue(high.contains("100%"))

        // out-of-range intensity is clamped before it reaches the prompt
        assertEquals(djStylePrompt(DjVoiceStyle.NIGHT, 100), djStylePrompt(DjVoiceStyle.NIGHT, 500))
    }

    @Test
    fun `pitch and rate scale toward the style at full intensity and stay neutral at zero`() {
        for (style in DjVoiceStyle.entries) {
            assertEquals(1f, style.effectivePitch(0), 1e-4f)
            assertEquals(1f, style.effectiveRate(0), 1e-4f)
            assertEquals(style.pitch, style.effectivePitch(100), 1e-4f)
            assertEquals(style.rate, style.effectiveRate(100), 1e-4f)
        }
        // midpoint sits halfway between neutral and the style target
        val mid = DjVoiceStyle.ENERGETIC.effectivePitch(50)
        assertEquals(1f + (DjVoiceStyle.ENERGETIC.pitch - 1f) * 0.5f, mid, 1e-4f)
    }

    @Test
    fun `android pitch and rate multiply persona and style then clamp`() {
        val settings = DjSpeechSettings(
            engine = DjVoiceEngine.ANDROID,
            style = DjVoiceStyle.ENERGETIC,
            intensity = 100,
        )
        val (pitch, rate) = androidDjPitchRate(settings, 1.0f, 1.0f)
        assertEquals(DjVoiceStyle.ENERGETIC.pitch, pitch, 1e-4f)
        assertEquals(DjVoiceStyle.ENERGETIC.rate, rate, 1e-4f)

        val (clampedHigh, clampedLow) = androidDjPitchRate(
            settings.copy(style = DjVoiceStyle.ENERGETIC, intensity = 100),
            personaPitch = 5f,
            personaRate = 0.1f,
        )
        assertEquals(1.4f, clampedHigh, 1e-4f)
        assertEquals(0.7f, clampedLow, 1e-4f)
    }

    @Test
    fun `catalog contains usable voices for every remote engine and handles unknown ids`() {
        // android uses the phone voice and custom endpoints supply their own; the rest ship a catalog
        assertTrue(DjVoiceCatalog.forEngine(DjVoiceEngine.ANDROID).isEmpty())
        assertTrue(DjVoiceCatalog.forEngine(DjVoiceEngine.CUSTOM).isEmpty())
        for (engine in DjVoiceEngine.entries) {
            val voices = DjVoiceCatalog.forEngine(engine)
            if (engine == DjVoiceEngine.ANDROID || engine == DjVoiceEngine.CUSTOM) {
                assertEquals("missing-id", DjVoiceCatalog.labelFor(engine, "missing-id"))
                continue
            }
            assertTrue("${engine.id} needs voices", voices.isNotEmpty())
            for (option in voices) {
                assertTrue(option.id.isNotBlank())
                assertTrue(option.label.isNotBlank())
            }
            val first = voices.first()
            assertEquals(first, DjVoiceCatalog.optionFor(engine, first.id))
            assertEquals(first.label, DjVoiceCatalog.labelFor(engine, first.id))
            assertEquals("missing-id", DjVoiceCatalog.labelFor(engine, "missing-id"))
            assertEquals(engine.label, DjVoiceCatalog.labelFor(engine, "  "))
        }
        assertNull(DjVoiceCatalog.optionFor(DjVoiceEngine.GEMINI, "does-not-exist"))
    }

    @Test
    fun `key capability flags match each engine`() {
        assertFalse(DjVoiceEngine.ANDROID.needsKey)
        assertFalse(DjVoiceEngine.CUSTOM.needsKey)
        assertTrue(DjVoiceEngine.CUSTOM.needsBaseUrl)
        assertTrue(DjVoiceEngine.AZURE.needsRegion)
        assertTrue(DjVoiceEngine.AZURE.canFetchVoices)
        assertTrue(DjVoiceEngine.ELEVENLABS.canFetchVoices)
        assertFalse(DjVoiceEngine.OPENAI.canFetchVoices)
        assertEquals("OpenAI", DjVoiceEngine.OPENAI.aiProviderId)
        assertEquals("Gemini", DjVoiceEngine.GEMINI.aiProviderId)
        assertEquals("Groq", DjVoiceEngine.GROQ.aiProviderId)
        assertNull(DjVoiceEngine.ELEVENLABS.aiProviderId)
    }
}
