package com.mochyy.mochymusic.radio.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DjVoiceRequestTest {
    @Test
    fun `openai speech urls normalize bases and keep explicit speech paths`() {
        assertEquals(
            "https://api.openai.com/v1/audio/speech",
            openAiSpeechUrl(DjVoiceEngine.OPENAI, ""),
        )
        assertEquals(
            "https://api.openai.com/v1/audio/speech",
            openAiSpeechUrl(DjVoiceEngine.OPENAI, "https://api.openai.com/v1/"),
        )
        assertEquals(
            "https://api.openai.com/v1/audio/speech",
            openAiSpeechUrl(DjVoiceEngine.OPENAI, "https://api.openai.com"),
        )
        assertEquals(
            "https://api.openai.com/v1/audio/speech",
            openAiSpeechUrl(DjVoiceEngine.OPENAI, "https://api.openai.com/v1/audio/speech"),
        )
        assertEquals(
            "https://api.groq.com/openai/v1/audio/speech",
            openAiSpeechUrl(DjVoiceEngine.GROQ, "  "),
        )
        assertEquals(
            "https://proxy.example.com/v1/audio/speech",
            openAiSpeechUrl(DjVoiceEngine.CUSTOM, "https://proxy.example.com/v1/"),
        )
        assertEquals("", openAiSpeechUrl(DjVoiceEngine.CUSTOM, ""))
    }

    @Test
    fun `provider urls build the expected paths`() {
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash-preview-tts:generateContent",
            geminiSpeechUrl(" gemini-2.5-flash-preview-tts "),
        )
        assertEquals(
            "https://api.elevenlabs.io/v1/text-to-speech/abc123?output_format=mp3_44100_128",
            elevenLabsSpeechUrl("abc123"),
        )
        assertEquals("https://api.elevenlabs.io/v1/voices", elevenLabsVoicesUrl())
        assertEquals("https://api.minimax.io/v1/t2a_v2", miniMaxSpeechUrl(""))
        assertEquals(
            "https://api.minimax.io/v1/t2a_v2?GroupId=g1",
            miniMaxSpeechUrl(" g1 "),
        )
        assertEquals(
            "https://southeastasia.tts.speech.microsoft.com/cognitiveservices/v1",
            azureSpeechUrl("SoutheastAsia"),
        )
        assertEquals(
            "https://southeastasia.tts.speech.microsoft.com/cognitiveservices/voices/list",
            azureVoicesUrl("SoutheastAsia"),
        )
    }

    @Test
    fun `openai body includes instructions only where supported`() {
        val gpt = openAiSpeechBody(
            DjVoiceEngine.OPENAI,
            "gpt-4o-mini-tts",
            "coral",
            "xin chào",
            "ấm áp",
        )
        assertTrue(gpt.contains("gpt-4o-mini-tts"))
        assertTrue(gpt.contains("\"voice\":\"coral\""))
        assertTrue(gpt.contains("xin chào"))
        assertTrue(gpt.contains("\"instructions\":\"ấm áp\""))
        assertTrue(gpt.contains("\"response_format\":\"mp3\""))

        // older tts-1 has no instructions field
        val tts1 = openAiSpeechBody(DjVoiceEngine.OPENAI, "tts-1", "alloy", "hi", "ấm áp")
        assertFalse(tts1.contains("instructions"))

        // custom endpoints always accept instructions but no blank ones
        val custom = openAiSpeechBody(DjVoiceEngine.CUSTOM, "tts-1", "v", "hi", "ấm áp")
        assertTrue(custom.contains("instructions"))
        val customBlank = openAiSpeechBody(DjVoiceEngine.CUSTOM, "tts-1", "v", "hi", "   ")
        assertFalse(customBlank.contains("instructions"))

        // groq asks for WAV and never sends instructions
        val groq = openAiSpeechBody(DjVoiceEngine.GROQ, "playai-tts", "Fritz-PlayAI", "hi", "x")
        assertTrue(groq.contains("\"response_format\":\"wav\""))
        assertFalse(groq.contains("instructions"))
    }

    @Test
    fun `gemini body wraps prompt, text and voice config`() {
        val body = geminiSpeechBody(
            voice = "Kore",
            prompt = "Giọng ấm",
            text = "Xin chào",
        )
        assertTrue(body.contains("\"voiceName\":\"Kore\""))
        assertTrue(body.contains("\"AUDIO\""))
        assertTrue(body.contains("Giọng ấm"))
        assertTrue(body.contains("Xin chào"))
    }

    @Test
    fun `elevenlabs body maps style and intensity into voice settings`() {
        val zero = elevenLabsSpeechBody("hi", "eleven_multilingual_v2", DjVoiceStyle.ENERGETIC, 0)
        val zeroJson = kotlinx.serialization.json.Json.parseToJsonElement(zero).let {
            it as kotlinx.serialization.json.JsonObject
        }
        assertEquals(
            "eleven_multilingual_v2",
            zeroJson["model_id"].toString().trim('"'),
        )
        val zeroSettings = zeroJson["voice_settings"] as kotlinx.serialization.json.JsonObject
        assertEquals(0.85, zeroSettings["stability"].toString().toDouble(), 1e-4)
        assertEquals(0.0, zeroSettings["style"].toString().toDouble(), 1e-4)
        assertEquals("true", zeroSettings["use_speaker_boost"].toString())

        val full = elevenLabsSpeechBody("hi", "eleven_multilingual_v2", DjVoiceStyle.ENERGETIC, 100)
        val fullSettings = (kotlinx.serialization.json.Json.parseToJsonElement(full)
            as kotlinx.serialization.json.JsonObject)["voice_settings"] as kotlinx.serialization.json.JsonObject
        assertEquals(DjVoiceStyle.ENERGETIC.elevenStyle.toDouble(), fullSettings["style"].toString().toDouble(), 1e-4)
        assertEquals(0.549, fullSettings["stability"].toString().toDouble(), 1e-3)
    }

    @Test
    fun `minimax body reflects style, intensity and language`() {
        val neutral = miniMaxSpeechBody("hi", "m", "Wise_Woman", DjVoiceStyle.NIGHT, 0)
        assertTrue(neutral.contains("\"emotion\":\"neutral\""))
        assertTrue(neutral.contains("\"speed\":1.0"))
        assertTrue(neutral.contains("\"pitch\":0"))

        val full = miniMaxSpeechBody("hi", "m", "Wise_Woman", DjVoiceStyle.ENERGETIC, 100)
        assertTrue(full.contains("\"emotion\":\"happy\""))
        assertTrue(full.contains("\"language_boost\":\"Vietnamese\""))
        assertTrue(full.contains("\"output_format\":\"hex\""))

        val customLang = miniMaxSpeechBody("hi", "m", "v", DjVoiceStyle.WARM, 50, "English")
        assertTrue(customLang.contains("\"language_boost\":\"English\""))
    }

    @Test
    fun `signed percent formats positive, negative and zero`() {
        assertEquals("+12%", signedPercent(12))
        assertEquals("-8%", signedPercent(-8))
        assertEquals("+0%", signedPercent(0))
    }

    @Test
    fun `xml escape covers all special characters`() {
        assertEquals(
            "a &amp; b &lt; c &gt; d &quot;e&quot; &apos;f&apos;",
            xmlEscape("a & b < c > d \"e\" 'f'"),
        )
    }

    @Test
    fun `azure ssml selects language, style degree and prosody`() {
        val vi = azureSsml(
            text = "Xin chào <bạn>",
            voice = "vi-VN-HoaiMyNeural",
            style = DjVoiceStyle.ENERGETIC,
            intensity = 100,
        )
        assertTrue(vi.contains("xml:lang=\"vi-VN\""))
        assertTrue(vi.contains("mstts:express-as style=\"cheerful\""))
        assertTrue(vi.contains("styledegree=\"1.80\""))
        assertTrue(vi.contains("rate=\"+8%\" pitch=\"+8%\""))
        assertTrue(vi.contains("Xin chào &lt;bạn&gt;"))
        assertTrue(vi.contains("name=\"vi-VN-HoaiMyNeural\""))

        val en = azureSsml(
            text = "Hello",
            voice = "en-US-AvaMultilingualNeural",
            style = DjVoiceStyle.NIGHT,
            intensity = 0,
        )
        assertTrue(en.contains("xml:lang=\"en-US\""))
        assertTrue(en.contains("styledegree=\"0.60\""))
        assertTrue(en.contains("rate=\"+0%\" pitch=\"+0%\""))

        val plain = azureSsml(
            text = "Hello",
            voice = "en-US-AvaMultilingualNeural",
            style = DjVoiceStyle.NIGHT,
            intensity = 50,
            includeStyle = false,
        )
        assertFalse(plain.contains("mstts:express-as"))
        assertTrue(plain.contains("Hello"))
    }

    @Test
    fun `hex to bytes accepts valid even hex and rejects malformed input`() {
        assertNull(hexToBytes(""))
        assertNull(hexToBytes("   "))
        assertNull(hexToBytes("abc"))
        assertNull(hexToBytes("zz"))
        val bytes = hexToBytes("00 ff 10\nAB")
        assertNotNull(bytes)
        assertEquals(listOf(0, 255, 16, 171), bytes!!.map { it.toInt() and 0xFF })
    }

    @Test
    fun `wav wrapper writes a canonical 44 byte header around pcm`() {
        val pcm = byteArrayOf(1, 2, 3, 4)
        val wav = wavFromPcm16(pcm, 24_000)
        assertEquals(44 + pcm.size, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))
        // little-endian RIFF size = 36 + data size
        assertEquals(40, leInt(wav, 4))
        assertEquals(24_000, leInt(wav, 24))
        assertEquals(48_000, leInt(wav, 28))
        assertEquals(4, leInt(wav, 40))
        assertEquals(listOf(1, 2, 3, 4), wav.drop(44).map { it.toInt() })
    }

    @Test
    fun `pcm sample rate reads mime type and clamps to supported range`() {
        assertEquals(24_000, pcmSampleRate(null))
        assertEquals(24_000, pcmSampleRate("audio/L16;codec=pcm;rate=24000"))
        assertEquals(16_000, pcmSampleRate("audio/L16;rate=16000"))
        assertEquals(24_000, pcmSampleRate("audio/L16;rate=100"))
        assertEquals(24_000, pcmSampleRate("audio/L16;rate=999999"))
        assertEquals(48_000, pcmSampleRate("audio/L16;rate=48000", default = 16_000))
    }

    private fun leInt(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
}
