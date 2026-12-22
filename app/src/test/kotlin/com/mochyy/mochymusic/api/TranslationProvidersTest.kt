package com.mochyy.mochymusic.api

import org.junit.Assert.assertEquals
import org.junit.Test

class TranslationProvidersTest {
    @Test
    fun freshInstallStartsWithGemini() {
        assertEquals("Gemini", TranslationProviders.effectiveProvider(null, ""))
        assertEquals("Gemini", TranslationProviders.effectiveProvider("", "   "))
        assertEquals("Gemini", TranslationProviders.effectiveProvider("", "AIzaGoogleKey"))
    }

    @Test
    fun olderOpenRouterKeyKeepsWorking() {
        assertEquals("OpenRouter", TranslationProviders.effectiveProvider(null, "sk-or-v1-abc"))
        assertEquals("OpenRouter", TranslationProviders.effectiveProvider("", "  sk-or-v1-abc  "))
        assertEquals("Gemini", TranslationProviders.effectiveProvider("", "gsk_abc"))
    }

    @Test
    fun savedChoiceAlwaysWins() {
        assertEquals("OpenRouter", TranslationProviders.effectiveProvider("OpenRouter", ""))
        assertEquals("Groq", TranslationProviders.effectiveProvider("Groq", "AIzaGoogleKey"))
        assertEquals("Gemini", TranslationProviders.effectiveProvider("Gemini", "sk-or-v1-abc"))
    }
}
