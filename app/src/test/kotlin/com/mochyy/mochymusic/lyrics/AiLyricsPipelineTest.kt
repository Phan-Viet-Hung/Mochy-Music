package com.mochyy.mochymusic.lyrics

import com.mochyy.mochymusic.api.SpeechToText
import com.mochyy.mochymusic.api.isBusyError
import com.mochyy.mochymusic.api.isLongQuotaError
import com.mochyy.mochymusic.api.isPermanentProviderError
import com.mochyy.mochymusic.api.normalizeLanguageCode
import com.mochyy.mochymusic.api.parseRetryAfterMs
import com.mochyy.mochymusic.api.parseTryAgainMs
import com.mochyy.mochymusic.api.transcribeRetryDelayMs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AiLyricsPipelineTest {
    private fun result(text: String, language: String? = null, confidence: Double? = null): SpeechToText.Result =
        SpeechToText.Result(
            language = language,
            words = text.split(" ").filter { it.isNotBlank() }.mapIndexed { index, word ->
                SpeechToText.Word(word, index * 300L, index * 300L + 250L)
            },
            segments = emptyList(),
            avgLogprob = confidence,
        )

    // ---- listener commit policy: never save a lyric from only the slices heard before an error ----

    @Test
    fun onlyWritesLyricsWhenEverySliceWasHeard() {
        assertTrue(AiLyricsListenPolicy.canWriteLyrics(totalSlices = 8, completedSlices = 8, heardWords = 60))
        assertFalse(AiLyricsListenPolicy.canWriteLyrics(totalSlices = 8, completedSlices = 7, heardWords = 60))
        assertFalse(AiLyricsListenPolicy.canWriteLyrics(totalSlices = 8, completedSlices = 8, heardWords = 4))
        assertFalse(AiLyricsListenPolicy.canWriteLyrics(totalSlices = 0, completedSlices = 0, heardWords = 60))
    }

    @Test
    fun normalizesLanguageNamesSoVietnameseSlicesAreNotHeardTwice() {
        assertEquals("vi", normalizeLanguageCode("Vietnamese"))
        assertEquals("vi", normalizeLanguageCode("vi-VN"))
        assertEquals("vi", normalizeLanguageCode("vi_VN"))
        assertEquals("vi", normalizeLanguageCode("TIẾNG VIỆT"))
        assertEquals("en", normalizeLanguageCode("English"))
        assertEquals("zh", normalizeLanguageCode("zh-CN"))
        assertNull(normalizeLanguageCode("null"))
        assertNull(normalizeLanguageCode("  "))

        val labelled = result("ngay nao con thieu vang bong em", language = "Vietnamese", confidence = -2.0)
        assertFalse(LyricsFinder.looksVietnamese(labelled.words.joinToString(" ") { it.text }))
        assertEquals("vi", AiLyricsListenPolicy.languageOf(labelled))
        assertFalse(
            AiLyricsListenPolicy.needsSecondHearing(
                labelled,
                vietnameseSong = true,
                metadataLatin = true,
                expectedScript = "latin",
            ),
        )
    }

    @Test
    fun onlyAsksForVietnameseAgainWhenTheReadingIsForeignOrUnsure() {
        val confidentLatin = result("ngay nao con thieu vang bong em", language = "en", confidence = -0.20)
        assertFalse(AiLyricsListenPolicy.needsSecondHearing(confidentLatin, true, true, "latin"))

        val unsureLatin = result("ngay nao con thieu vang bong em", language = "en", confidence = -0.40)
        assertTrue(AiLyricsListenPolicy.needsSecondHearing(unsureLatin, true, true, "latin"))

        val markedVietnamese = result("Ngày nào còn thiếu vắng bóng em", language = "en", confidence = -0.90)
        assertFalse(AiLyricsListenPolicy.needsSecondHearing(markedVietnamese, true, true, "latin"))

        val han = result("今天的夜晚真的很美", language = "zh", confidence = -0.10)
        assertTrue(AiLyricsListenPolicy.needsSecondHearing(han, true, true, "latin"))

        val foreignLatin = result("hello world this is a song", language = "en", confidence = -0.10)
        assertFalse(AiLyricsListenPolicy.needsSecondHearing(foreignLatin, false, true, null))

        val unsureForeignLatin = result("hello world this is a song", language = "en", confidence = -0.60)
        assertTrue(AiLyricsListenPolicy.needsSecondHearing(unsureForeignLatin, false, true, null))
    }

    @Test
    fun dropsOnlyUnsureForeignScriptAndKeepsTheBetterHearing() {
        val shakyHan = result("今天的夜晚真的很美", language = "zh", confidence = -1.10)
        assertTrue(AiLyricsListenPolicy.isForeignScript(shakyHan, "latin"))

        val sureHan = result("今天的夜晚真的很美", language = "zh", confidence = -0.40)
        assertFalse(AiLyricsListenPolicy.isForeignScript(sureHan, "latin"))

        val vietnamese = result("đêm nay trời sáng", language = "vi", confidence = -2.0)
        assertFalse(AiLyricsListenPolicy.isForeignScript(vietnamese, "latin"))
        assertFalse(AiLyricsListenPolicy.isForeignScript(shakyHan, null))

        val retryVietnamese = result("đêm nay trời sáng lắm", language = "vi", confidence = -0.30)
        val shakySureHan = result("今天的夜晚真的很美", language = "zh", confidence = -0.90)
        assertSame(
            retryVietnamese,
            AiLyricsListenPolicy.pickHearing(shakySureHan, retryVietnamese, vietnameseSong = true),
        )

        val firstVietnamese = result("Ngày nào còn thiếu vắng bóng em", language = null, confidence = -0.70)
        val retryEnglish = result("ngay nao con thieu vang bong em", language = "en", confidence = 0.0)
        assertSame(firstVietnamese, AiLyricsListenPolicy.pickHearing(firstVietnamese, retryEnglish, vietnameseSong = true))

        val firstLatin = result("hello world this is a song", language = "en", confidence = -0.60)
        val retryStillHan = result("今天的夜晚真的很美", language = "zh", confidence = -0.20)
        assertSame(firstLatin, AiLyricsListenPolicy.pickHearing(firstLatin, retryStillHan, vietnameseSong = false))
    }

    @Test
    fun readsWordsOrSentenceSegmentsFromATranscriberAnswer() {
        val withWords = SpeechToText.Result(
            language = null,
            words = listOf(SpeechToText.Word("xin", 0L, 100L), SpeechToText.Word("chào", 100L, 200L)),
            segments = listOf(SpeechToText.Word("ignored", 0L, 200L)),
        )
        assertEquals("xin chào", AiLyricsListenPolicy.answerText(withWords))

        val onlySegments = SpeechToText.Result(
            language = null,
            words = emptyList(),
            segments = listOf(SpeechToText.Word("câu một", 0L, 100L), SpeechToText.Word("câu hai", 100L, 200L)),
        )
        assertEquals("câu một câu hai", AiLyricsListenPolicy.answerText(onlySegments))
    }

    // ---- provider 429/quota handling: wait out a transient window, stop at a spent quota or refused key ----

    @Test
    fun parsesRetryWindowsFromHeadersAndBodies() {
        assertEquals(12_000L, parseRetryAfterMs("12"))
        assertEquals(2_500L, parseRetryAfterMs("2.5"))
        assertEquals(0L, parseRetryAfterMs("0"))
        assertNull(parseRetryAfterMs("not a number"))
        assertNull(parseRetryAfterMs(null))

        assertEquals(6_500L, parseTryAgainMs("Rate limit reached. Please try again in 6.5s."))
        assertEquals(80_000L, parseTryAgainMs("Please try again in 1m20s"))
        assertEquals(500L, parseTryAgainMs("Please try again in 500ms"))
        assertEquals(3_723_000L, parseTryAgainMs("try again in 1h2m3s"))
        assertNull(parseTryAgainMs("try again in 0s"))
        assertNull(parseTryAgainMs("no duration here"))
    }

    @Test
    fun waitsForTransientRateLimitsAndStopsForLongQuotaOrPermanentRefusal() {
        val transient = "HTTP 429: Rate limit reached on tokens per minute (TPM). Please try again in 6.5s."
        assertTrue(isBusyError(transient))
        assertFalse(isPermanentProviderError(transient))
        assertFalse(isLongQuotaError(transient))
        assertEquals(5_000L, transcribeRetryDelayMs(transient, retryAfterMs = 5_000L, round = 0))
        assertEquals(6_500L, transcribeRetryDelayMs(transient, retryAfterMs = null, round = 0))
        assertEquals(1_500L, transcribeRetryDelayMs("HTTP 503: Service Unavailable", null, 0))
        assertEquals(6_000L, transcribeRetryDelayMs("HTTP 502: bad gateway", null, 2))

        // a token count inside a 429 body is not a 401 status and must not stop the retry
        val withBigCount = "HTTP 429: Rate limit reached, Requested 401 tokens. Please try again in 3s."
        assertFalse(isPermanentProviderError(withBigCount))
        assertEquals(3_000L, transcribeRetryDelayMs(withBigCount, null, 0))
        assertFalse(isBusyError("HTTP 400: Requested 500 tokens is invalid"))

        val perDay = "HTTP 429: Rate limit reached on tokens per day (TPD): Limit 1000, Used 1000."
        assertTrue(isLongQuotaError(perDay))
        assertNull(transcribeRetryDelayMs(perDay, retryAfterMs = 60_000L, round = 0))

        val audioPerHour = "HTTP 429: Rate limit reached on audio seconds per hour (ASH)."
        assertTrue(isLongQuotaError(audioPerHour))
        assertNull(transcribeRetryDelayMs(audioPerHour, null, 0))

        val tooLong = "HTTP 429: Rate limit reached. Please try again in 2m."
        assertNull(transcribeRetryDelayMs(tooLong, null, 0))

        val refusedKey = "HTTP 401: Incorrect API key provided."
        assertTrue(isPermanentProviderError(refusedKey))
        assertNull(transcribeRetryDelayMs(refusedKey, retryAfterMs = 5_000L, round = 0))
        assertTrue(isPermanentProviderError("HTTP 404: model_not_found"))
        assertNull(transcribeRetryDelayMs("HTTP 400: unsupported response_format", null, 0))
    }

    // ---- title candidate needs probe evidence ----

    @Test
    fun titleCandidateNeedsProbeEvidenceAndPicksBestMatch() {
        val official = listOf(
            "Thành đô khác xưa nhiều",
            "Em cũng vậy",
            "Hàng cây đã thưa dần",
            "Anh vẫn đây",
        )
        val unrelated = listOf("Một bài khác hoàn toàn", "Không liên quan gì cả")
        val wrongTitleMatch = CanonicalSong("Thành Đô", "Khác", unrelated)
        val right = CanonicalSong("Thành Đô", "Gurbane", official)
        val title = "Thành Đô (Tyon Remix)"

        val exactProbes = official.take(3)
        assertSame(right, LyricsFinder.chooseTitleCandidate(listOf(wrongTitleMatch, right), title, exactProbes))
        assertNull(LyricsFinder.chooseTitleCandidate(listOf(wrongTitleMatch), title, exactProbes))

        // a heavily misheard recording can match under half its probes and still be the right title
        val shakyProbes = listOf(
            official[0],
            official[1],
            "Hoàn toàn xa lạ một",
            "Chẳng liên quan chút nào",
            "Bài khác nữa đây",
        )
        assertEquals(2, LyricsFinder.probeMatches(right, shakyProbes))
        assertEquals(0.4f, LyricsFinder.probeScore(right, shakyProbes), 0.001f)
        assertSame(right, LyricsFinder.chooseTitleCandidate(listOf(wrongTitleMatch, right), title, shakyProbes))
    }

    // ---- full ~100 line song: middle anchors only, merge keeps every other heard line ----

    private fun officialWord(line: Int): String {
        val letter = ('a' + line % 26)
        val repeats = 3 + (line / 26) * 4
        return letter + "x".repeat(repeats)
    }

    private fun officialLineText(line: Int): String = List(4) { officialWord(line) }.joinToString(" ")

    private fun slotLine(slot: Int, text: String): HeardLine {
        val start = slot * SLOT_MS
        val words = text.split(" ").filter { it.isNotEmpty() }.mapIndexed { index, word ->
            val wordStart = start + index * 400L
            HeardWord(word, wordStart, wordStart + 320L)
        }
        return HeardLine(words)
    }

    @Test
    fun hundredLineSongKeepsEveryUncoveredHeardLineAroundMiddleAnchors() {
        val official = (0 until 100).map { officialLineText(it) }
        val heard = (0 until 100).map { slot ->
            val text = when (slot) {
                in 25..34, in 65..74 -> official[slot]
                else -> FOREIGN_TEXT
            }
            slotLine(slot, text)
        }
        val song = CanonicalSong("Bài Dài", "Nghệ Sĩ", official)

        val alignment = LyricsFinder.alignSectionDetailed(song, heard)
        assertNotNull(alignment)
        alignment!!
        val alignedTexts = alignment.lines.map { line -> line.joinToString(" ") { it.text } }
        val expectedAligned = (25..34).map { official[it] } + (65..74).map { official[it] }
        assertEquals(expectedAligned, alignedTexts)
        assertEquals((25..34).toSet() + (65..74).toSet(), alignment.coveredHeardLines)

        val uncovered = LyricsAssembly.uncoveredIndices(heard, alignment.coveredHeardLines)
        assertEquals(80, uncovered.size)
        assertEquals((0..24) + (35..64) + (75..99), uncovered)

        val cleaned = heard.map { LyricsFinder.tidyText(it.text) }
        val merged = LyricsAssembly.merge(
            heard = heard,
            aligned = alignment.lines,
            coveredHeardLines = alignment.coveredHeardLines,
            cleanedHeardTexts = cleaned,
            repairedUncovered = null,
        )
        val expected = (0 until 100).map { slot ->
            if (slot in 25..34 || slot in 65..74) official[slot] else FOREIGN_TEXT
        }
        val mergedTexts = merged.map { line -> line.joinToString(" ") { it.text } }
        assertEquals(100, merged.size)
        assertEquals(expected, mergedTexts)

        // final timing pass must keep every line and its order, strictly moving forward in time
        val refined = LyricsFinder.refineTiming(merged)
        assertEquals(100, refined.size)
        assertEquals(expected, refined.map { line -> line.joinToString(" ") { it.text } })
        var previousStart = Long.MIN_VALUE
        for (line in refined) {
            assertTrue(line.isNotEmpty())
            assertTrue(line.first().startMs >= previousStart)
            previousStart = line.first().startMs
            for (word in line) {
                assertTrue(word.startMs < word.endMs)
            }
        }
    }

    // ---- merge writes repaired lines on their heard clock without duplicating covered lines ----

    @Test
    fun mergesRepairedUncoveredLinesWithoutDuplicatingCoveredOnes() {
        val heard = listOf(
            slotLine(0, "sai một dòng đầu"),
            slotLine(5, "dòng chính giữa"),
            slotLine(10, "sai dòng cuối cùng"),
        )
        val aligned = listOf(
            listOf(
                HeardWord("dòng", 5 * SLOT_MS, 5 * SLOT_MS + 260L),
                HeardWord("chính", 5 * SLOT_MS + 400L, 5 * SLOT_MS + 660L),
                HeardWord("giữa", 5 * SLOT_MS + 800L, 5 * SLOT_MS + 1060L),
            ),
        )
        val cleaned = heard.map { LyricsFinder.tidyText(it.text) }
        assertEquals(listOf(0, 2), LyricsAssembly.uncoveredIndices(heard, setOf(1)))

        val merged = LyricsAssembly.merge(
            heard = heard,
            aligned = aligned,
            coveredHeardLines = setOf(1),
            cleanedHeardTexts = cleaned,
            repairedUncovered = listOf("sửa dòng đầu", "sửa dòng cuối"),
        )
        val texts = merged.map { line -> line.joinToString(" ") { it.text } }
        assertEquals(listOf("sửa dòng đầu", "dòng chính giữa", "sửa dòng cuối"), texts)
        assertEquals(0L, merged[0].first().startMs)
        assertEquals(5 * SLOT_MS, merged[1].first().startMs)
        assertEquals(10 * SLOT_MS, merged[2].first().startMs)
        assertEquals(seenTimes(heard[0].words), seenTimes(LyricsAssembly.fitWords("sai một dòng đầu", heard[0].words)))
        val fewerWords = LyricsAssembly.fitWords("hai chữ", heard[0].words)
        assertEquals(2, fewerWords.size)
        assertEquals(heard[0].words.first().startMs, fewerWords.first().startMs)
        assertTrue(fewerWords.last().endMs <= heard[0].words.last().endMs)
    }

    private fun seenTimes(words: List<HeardWord>): List<Pair<Long, Long>> =
        words.map { it.startMs to it.endMs }

    private companion object {
        const val SLOT_MS = 3_000L
        const val FOREIGN_TEXT = "zz yy xx ww"
    }
}
