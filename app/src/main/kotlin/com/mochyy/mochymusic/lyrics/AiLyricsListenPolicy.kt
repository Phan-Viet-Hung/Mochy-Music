// decision rules of the listener, kept free of Android types so the whole "never save a partial lyric" and
// "do not spend a second request on a slice that was already heard right" policy can be unit tested offline

package com.mochyy.mochymusic.lyrics

import com.mochyy.mochymusic.api.SpeechToText
import com.mochyy.mochymusic.api.normalizeLanguageCode
import java.util.Locale

internal object AiLyricsListenPolicy {
    private const val RetryLogprob = -0.55
    private const val DropForeignLogprob = -0.9

    /** The words a transcriber answer carries, whether it gave word times or only sentence sized pieces. */
    fun answerText(result: SpeechToText.Result): String = buildString {
        if (result.words.isNotEmpty()) {
            result.words.forEach { append(it.text).append(' ') }
        } else {
            result.segments.forEach { append(it.text).append(' ') }
        }
    }.trim()

    fun languageOf(result: SpeechToText.Result): String? = normalizeLanguageCode(result.language)

    fun confidence(result: SpeechToText.Result): Double = result.avgLogprob ?: 0.0

    /**
     * Whether a heard slice should be heard again in Vietnamese. A Vietnamese-named song answered in another script
     * is re-heard in Vietnamese; a Latin answer that already reads Vietnamese (or is labelled Vietnamese, in the code
     * or full name form whisper endpoints use) is kept as it is. A Latin answer with no Vietnamese marks is only
     * re-heard when the model itself was unsure, so a confident foreign verse in a mashup and an extra rate-limit
     * consuming request are both avoided. Another Latin-titled song is re-heard only when the model was unsure.
     */
    fun needsSecondHearing(
        result: SpeechToText.Result,
        vietnameseSong: Boolean,
        metadataLatin: Boolean,
        expectedScript: String?,
    ): Boolean {
        val text = answerText(result)
        if (text.isBlank()) return false
        val script = LyricsFinder.scriptFamily(text)
        val language = languageOf(result)
        val sure = confidence(result)
        if (vietnameseSong) {
            if (script != "latin") return true
            if (language == "vi" || LyricsFinder.looksVietnamese(text)) return false
            return sure < -0.25
        }
        if (expectedScript != null && script != expectedScript) return sure < RetryLogprob
        if (metadataLatin && script != "latin") return sure < -0.35
        // a Latin title with a Latin answer the model itself is unsure of could still be Vietnamese singing heard
        // as English or French; a confident Latin answer is kept as it is
        if (metadataLatin && script == "latin" && language != null && language != "vi") return sure < RetryLogprob
        return false
    }

    /**
     * Chooses between the auto-detected reading and the Vietnamese one. A forced wrong language lowers whisper's
     * own confidence, so the reading the model was surer of wins, and a Vietnamese answer is preferred when the song's
     * own name says Vietnamese and the two readings are close.
     */
    fun pickHearing(
        first: SpeechToText.Result,
        retry: SpeechToText.Result,
        vietnameseSong: Boolean,
    ): SpeechToText.Result {
        val firstText = answerText(first)
        val retryText = answerText(retry)
        val firstLatin = LyricsFinder.scriptFamily(firstText) == "latin"
        val retryLatin = LyricsFinder.scriptFamily(retryText) == "latin"
        // the retry was asked in Vietnamese; an answer in yet another script means the request did not take
        if (!retryLatin && firstLatin) return first
        val firstVi = lyricsAreVietnamese(first, firstText)
        val retryVi = lyricsAreVietnamese(retry, retryText)
        if (vietnameseSong) {
            // a forced Vietnamese reading must be at least as confident as the first one to win, otherwise the
            // first was a real foreign verse inside a Vietnamese song; a provider that reports no confidence
            // cannot say which reading is better, so the Vietnamese one is preferred for a Vietnamese song
            if (retryVi && !firstVi) {
                val comparable = first.avgLogprob != null && retry.avgLogprob != null
                return if (!comparable || confidence(retry) > confidence(first)) retry else first
            }
            if (firstVi && !retryVi) return first
        }
        if (retryLatin && !firstLatin && confidence(retry) >= confidence(first) - 0.15) return retry
        return if (confidence(retry) > confidence(first) + 0.1) retry else first
    }

    private fun lyricsAreVietnamese(result: SpeechToText.Result, text: String): Boolean =
        languageOf(result) == "vi" || LyricsFinder.looksVietnamese(text)

    /** A confident answer in a script this song never uses: better a missing slice than wrong-script words in a line. */
    fun isForeignScript(result: SpeechToText.Result, expectedScript: String?): Boolean {
        if (expectedScript == null) return false
        val text = answerText(result)
        if (text.isBlank()) return false
        if (LyricsFinder.scriptFamily(text) == expectedScript) return false
        return confidence(result) < DropForeignLogprob
    }

    /**
     * The lyric may only be committed once every audio slice was actually answered. A run stopped by a provider
     * error halfway through must report the error instead of saving the first few slices as if they were the song.
     */
    fun canWriteLyrics(
        totalSlices: Int,
        completedSlices: Int,
        heardWords: Int,
        minHeardWords: Int = 5,
    ): Boolean = totalSlices > 0 && completedSlices == totalSlices && heardWords >= minHeardWords
}
