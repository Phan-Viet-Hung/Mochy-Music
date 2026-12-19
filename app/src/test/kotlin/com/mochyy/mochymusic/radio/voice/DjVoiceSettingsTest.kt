package com.mochyy.mochymusic.radio.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class DjVoiceSettingsTest {
    @Test
    fun `dedicated key wins over the shared ai key`() {
        assertEquals(
            "own-key",
            resolveDjApiKey(
                engine = DjVoiceEngine.OPENAI,
                dedicatedKey = " own-key ",
                aiProvider = "OpenAI",
                aiKey = "shared-key",
            ),
        )
    }

    @Test
    fun `blank dedicated key reuses shared ai key only for the same vendor`() {
        assertEquals(
            "shared-key",
            resolveDjApiKey(
                engine = DjVoiceEngine.OPENAI,
                dedicatedKey = "",
                aiProvider = "OpenAI",
                aiKey = " shared-key ",
            ),
        )
        assertEquals(
            "",
            resolveDjApiKey(
                engine = DjVoiceEngine.OPENAI,
                dedicatedKey = "",
                aiProvider = "Gemini",
                aiKey = "shared-key",
            ),
        )
        assertEquals(
            "",
            resolveDjApiKey(
                engine = DjVoiceEngine.OPENAI,
                dedicatedKey = "   ",
                aiProvider = "Gemini",
                aiKey = "shared-key",
            ),
        )
    }

    @Test
    fun `engines without a shared vendor never borrow the shared key`() {
        assertEquals(
            "",
            resolveDjApiKey(
                engine = DjVoiceEngine.AZURE,
                dedicatedKey = "",
                aiProvider = "Azure",
                aiKey = "shared-key",
            ),
        )
        assertEquals(
            "",
            resolveDjApiKey(
                engine = DjVoiceEngine.CUSTOM,
                dedicatedKey = "",
                aiProvider = "Custom",
                aiKey = "shared-key",
            ),
        )
        assertEquals(
            "",
            resolveDjApiKey(
                engine = DjVoiceEngine.ANDROID,
                dedicatedKey = "",
                aiProvider = "OpenAI",
                aiKey = "shared-key",
            ),
        )
    }

    @Test
    fun `dedicated key works even when shared provider does not match`() {
        assertEquals(
            "own-key",
            resolveDjApiKey(
                engine = DjVoiceEngine.GEMINI,
                dedicatedKey = "own-key",
                aiProvider = "OpenAI",
                aiKey = "shared-key",
            ),
        )
    }
}
