package com.mochyy.mochymusic.lyrics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AiListenLanguagesTest {
    @Test
    fun defaultsToVietnameseWhenNothingWasPicked() {
        assertEquals(listOf("vi"), AiListenLanguages.parse(null))
        assertEquals(listOf("vi"), AiListenLanguages.parse(""))
        assertEquals(listOf("vi"), AiListenLanguages.parse("   "))
        assertEquals("vi", AiListenLanguages.Default)
    }

    @Test
    fun readsAndWritesThePickedLanguagesInOrder() {
        assertEquals(listOf("vi", "en", "zh"), AiListenLanguages.parse(" VI, en ,zh,vi "))
        assertEquals("vi,en,zh", AiListenLanguages.serialize(listOf("VI", "en", "zh", "vi")))
        assertEquals("vi", AiListenLanguages.serialize(emptyList()))
        assertEquals("vi", AiListenLanguages.serialize(listOf("  ")))
    }

    @Test
    fun knowsVietnameseAndTheSharedScript() {
        assertTrue(AiListenLanguages.includesVietnamese(listOf("vi")))
        assertTrue(AiListenLanguages.includesVietnamese(listOf("en", "vi-VN")))
        assertFalse(AiListenLanguages.includesVietnamese(listOf("en", "zh")))

        assertEquals("latin", AiListenLanguages.expectedScript(listOf("vi", "en")))
        assertEquals("han", AiListenLanguages.expectedScript(listOf("zh")))
        assertEquals("kana", AiListenLanguages.expectedScript(listOf("ja")))
        assertEquals("cyrillic", AiListenLanguages.expectedScript(listOf("ru", "uk")))
        assertNull(AiListenLanguages.expectedScript(listOf("vi", "zh")))
        assertNull(AiListenLanguages.expectedScript(listOf("vi", "hi")))
    }
}
