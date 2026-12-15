// the lyricist: when a song has no lyrics, or its lyrics do not fit the video's own captions, it listens to
// the caption track, turns the spoken words into timed lines, and lets the chosen AI clean them up without inventing any

package com.mochyy.mochymusic.lyrics

import android.content.Context
import android.util.LruCache
import com.mochyy.mochymusic.api.OpenRouterService
import com.mochyy.mochymusic.api.TranslationProviders
import com.mochyy.mochymusic.backend.CatalogBackend
import com.mochyy.mochymusic.constants.AiLyricsKey
import com.mochyy.mochymusic.constants.AiProviderKey
import com.mochyy.mochymusic.constants.DeeplApiKey
import com.mochyy.mochymusic.constants.OpenRouterApiKey
import com.mochyy.mochymusic.constants.OpenRouterBaseUrlKey
import com.mochyy.mochymusic.constants.OpenRouterModelKey
import com.mochyy.mochymusic.db.entities.LyricsEntity
import com.mochyy.mochymusic.models.MediaMetadata
import com.mochyy.mochymusic.module.catalog.CaptionCue
import com.mochyy.mochymusic.module.catalog.CaptionTrackInfo
import com.mochyy.mochymusic.module.catalog.VideoCaptionsInfo
import com.mochyy.mochymusic.ui.player.findOfficialMusicVideoId
import com.mochyy.mochymusic.utils.OfflineMode
import com.mochyy.mochymusic.utils.dataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import java.util.Locale
import kotlin.math.max

object AiLyrics {
    /** The provider name saved beside a generated row, so the source picker can show where it came from. */
    const val ProviderName = "Mochy AI"

    private class TimedLine(val startMs: Long, var endMs: Long, var text: String)

    // a song that had nothing to listen to is left alone for a while instead of asking the captions again on every play
    private val misses = LruCache<String, Long>(96)

    /**
     * Writes timed lyrics for [mediaMetadata] from the song's own captions.
     *
     * [existingLyrics] is the best lyrics a provider already found. They are kept unless they are missing, untimed,
     * or (for a music video) clearly disagree with the words in its captions. [force] skips that judgement and the
     * short miss cache, for the listener asking by hand.
     */
    suspend fun generate(
        context: Context,
        mediaMetadata: MediaMetadata,
        existingLyrics: String? = null,
        force: Boolean = false,
    ): LyricsWithProvider? = withContext(Dispatchers.IO) {
        if (OfflineMode.isOn) return@withContext null
        if (!force && context.dataStore.data.first()[AiLyricsKey] == false) return@withContext null

        val existing = existingLyrics
            ?.takeIf { it.isNotBlank() && it != LyricsEntity.LYRICS_NOT_FOUND && it != LyricsHelper.NoConnectionProvider }
        if (existing != null && !force && !needsRepair(mediaMetadata, existing)) return@withContext null

        val key = "${mediaMetadata.id}|${existing?.hashCode() ?: 0}"
        if (!force) {
            val missedAt = misses.get(key)
            if (missedAt != null && System.currentTimeMillis() - missedAt < MissRetryMs) return@withContext null
        }

        val captions = captionsFor(mediaMetadata)
        val track = captions?.let(::chooseTrack)
        val cues = if (captions != null && track != null) VideoCaptionSource.cues(captions, track) else null
        var lines = cues?.let(::linesFromCues).orEmpty().filter { it.text.isNotBlank() }
        if (lines.size < MinLines) {
            misses.put(key, System.currentTimeMillis())
            return@withContext null
        }

        // timed lyrics that already agree with the captions are not a mismatch, whatever the song is
        if (existing != null && !force) {
            val existingLines = LyricsUtils.parseLyrics(existing)
            if (existingLines.size >= MinLines && !LyricsUtils.isUnsynced(existingLines)) {
                val aligned = captions?.let { VideoCaptionSource.align(it, existingLines) }
                val usable = existingLines.count { !it.isBackground && it.text.isNotBlank() }
                if (aligned != null && aligned.alignment.matchedLines * 2 >= usable) return@withContext null
            }
        }

        val cleaned = cleanWithAi(context, lines)
        if (cleaned != null && cleaned.size == lines.size) {
            lines = lines.mapIndexed { index, line -> line.also { it.text = cleaned[index].ifBlank { line.text } } }
        }

        val lrc = toLrc(lines)
        if (lrc.isBlank()) {
            misses.put(key, System.currentTimeMillis())
            return@withContext null
        }
        misses.remove(key)
        LyricsWithProvider(lrc, ProviderName)
    }

    private suspend fun captionsFor(mediaMetadata: MediaMetadata): VideoCaptionsInfo? {
        if (!CatalogBackend.isAvailable.value) return null
        val videoId = if (mediaMetadata.isVideoSong) {
            mediaMetadata.id
        } else {
            withTimeoutOrNull(15_000L) {
                runCatching {
                    findOfficialMusicVideoId(
                        mediaMetadata.title,
                        mediaMetadata.artists.joinToString { it.name },
                    )
                }.getOrNull()
            }
        } ?: return null
        return withTimeoutOrNull(15_000L) { runCatching { VideoCaptionSource.captions(videoId) }.getOrNull() }
    }

    // auto captions follow the sung words; uploaded tracks are often a translation and only used when there is nothing else
    private fun chooseTrack(captions: VideoCaptionsInfo): CaptionTrackInfo? {
        val tracks = captions.tracks
        if (tracks.isEmpty()) return null
        return tracks.firstOrNull { it.isAutoGenerated } ?: tracks.first()
    }

    private fun needsRepair(mediaMetadata: MediaMetadata, existing: String): Boolean {
        val lines = LyricsUtils.parseLyrics(existing)
        if (lines.size < MinLines) return true
        if (LyricsUtils.isUnsynced(lines)) return true
        // only a music video can be checked without searching for another video
        return mediaMetadata.isVideoSong
    }

    private fun linesFromCues(cues: List<CaptionCue>): List<TimedLine> {
        val merged = ArrayList<TimedLine>(cues.size)
        for (cue in cues.sortedBy { it.startMs }) {
            if (cue.endMs <= cue.startMs) continue
            val text = cleanCue(cue.text)
            if (text.blankWords() < 2) continue
            val last = merged.lastOrNull()
            if (last != null && cue.startMs - last.endMs <= MergeGapMs && last.text.length < MaxLineChars) {
                val next = mergeRolling(last.text, text)
                if (next.equals(last.text, ignoreCase = true)) {
                    last.endMs = max(last.endMs, cue.endMs)
                    continue
                }
                if (next.length <= MaxLineChars && !last.text.endsSentence()) {
                    last.text = next
                    last.endMs = max(last.endMs, cue.endMs)
                    continue
                }
            }
            merged += TimedLine(cue.startMs, cue.endMs, text)
        }
        val split = ArrayList<TimedLine>(merged.size)
        for (line in merged) splitLong(line, split)
        return split.take(MaxLines)
    }

    // youtube's rolling captions repeat the line that is already on screen; keep the fuller copy instead of doubling it
    private fun mergeRolling(previous: String, next: String): String = when {
        next.startsWith(previous, ignoreCase = true) -> next
        previous.startsWith(next, ignoreCase = true) -> previous
        next.equals(previous, ignoreCase = true) -> previous
        else -> "$previous $next"
    }

    private fun splitLong(line: TimedLine, into: MutableList<TimedLine>) {
        if (line.text.length <= MaxLineChars) {
            into += line
            return
        }
        val words = line.text.split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.isEmpty()) return
        val chunks = ArrayList<List<String>>()
        var current = ArrayList<String>()
        var length = 0
        for (word in words) {
            val added = if (current.isEmpty()) word.length else length + 1 + word.length
            if (current.isNotEmpty() && added > SplitAtChars) {
                chunks += current
                current = ArrayList()
                length = 0
            }
            current += word
            length = if (length == 0) word.length else length + 1 + word.length
        }
        if (current.isNotEmpty()) chunks += current
        if (chunks.isEmpty()) return
        val totalChars = chunks.sumOf { chunk -> chunk.sumOf { it.length + 1 } }.coerceAtLeast(1)
        val span = (line.endMs - line.startMs).coerceAtLeast(chunks.size * 400L)
        var at = line.startMs
        chunks.forEachIndexed { index, chunk ->
            val share = chunk.sumOf { it.length + 1 }.toFloat() / totalChars
            val end = if (index == chunks.lastIndex) line.endMs else (at + (span * share).toLong()).coerceAtMost(line.endMs)
            into += TimedLine(at, end, chunk.joinToString(" "))
            at = end
        }
    }

    private fun cleanCue(raw: String): String {
        var text = raw.replace('\n', ' ').replace('\r', ' ').trim()
        text = text.replace(LeadingMarkers, " ")
        text = NoiseTag.replace(text) { match ->
            if (match.groupValues[1].trim().lowercase(Locale.ROOT) in NoiseWords) " " else match.value
        }
        text = MusicNote.replace(text, " ")
        text = SpeakerPrefix.replace(text, "")
        text = text.replace(Regex("\\s+"), " ").trim()
        return text.trim('-', '–', '—', '>', ' ').trim()
    }

    private suspend fun cleanWithAi(context: Context, lines: List<TimedLine>): List<String>? {
        if (lines.isEmpty()) return null
        val preferences = context.dataStore.data.first()
        val providerId = preferences[AiProviderKey] ?: "OpenRouter"
        val provider = TranslationProviders.of(providerId)
        if (!provider.isAi) return null
        val apiKey = preferences[OpenRouterApiKey].orEmpty()
        val deepLKey = preferences[DeeplApiKey].orEmpty()
        if (!TranslationProviders.hasKeyFor(providerId, apiKey, deepLKey)) return null
        val baseUrl = TranslationProviders.chatUrl(providerId, preferences[OpenRouterBaseUrlKey].orEmpty())
        val model = preferences[OpenRouterModelKey].orEmpty().ifBlank { provider.defaultModel }

        // a long song is cleaned a verse at a time so one huge answer never gets cut off
        val cleaned = ArrayList<String>(lines.size)
        var index = 0
        var chunks = 0
        while (index < lines.size && chunks < MaxCleanChunks) {
            val chunk = lines.subList(index, minOf(index + CleanChunk, lines.size))
            val answer = askCleaner(chunk, apiKey, baseUrl, model) ?: return null
            if (answer.size != chunk.size) return null
            cleaned += answer
            index += chunk.size
            chunks++
        }
        return cleaned.takeIf { it.size == lines.size }
    }

    private suspend fun askCleaner(
        chunk: List<TimedLine>,
        apiKey: String,
        baseUrl: String,
        model: String,
    ): List<String>? {
        val numbered = chunk.mapIndexed { index, line -> "${index + 1}. ${line.text}" }.joinToString("\n")
        val system = """
            Bạn là người dọn lời bài hát, không phải người sáng tác.
            Chỉ sửa lỗi chính tả, dấu câu, viết hoa và bỏ các tiếng ồn như [Music], (Applause), lời dẫn của người quay.
            Tuyệt đối không thêm, không bớt, không dịch và không viết lại ý. Giữ nguyên ngôn ngữ gốc.
            Trả về DUY NHẤT một JSON array gồm đúng ${chunk.size} chuỗi, mỗi chuỗi là một dòng đã dọn.
        """.trimIndent()
        val user = """
            Dưới đây là các dòng nghe được từ phụ đề của bài hát. Hãy dọn từng dòng và trả về đúng thứ tự.
            Không gộp dòng, không tách dòng, không thêm dòng mới.

            $numbered
        """.trimIndent()
        val answer = withTimeoutOrNull(45_000L) {
            runCatching {
                OpenRouterService.complete(
                    systemPrompt = system,
                    userPrompt = user,
                    apiKey = apiKey,
                    baseUrl = baseUrl,
                    model = model,
                    maxTokens = (chunk.size * 80 + 300).coerceAtMost(8_000),
                    temperature = 0.15,
                ).getOrNull()
            }.getOrNull()
        } ?: return null
        val array = parseArray(answer) ?: return null
        return array.takeIf { it.size == chunk.size }
    }

    private fun parseArray(raw: String): List<String>? {
        val start = raw.indexOf('[')
        val end = raw.lastIndexOf(']')
        if (start < 0 || end <= start) return null
        return runCatching {
            val array = JSONArray(raw.substring(start, end + 1))
            (0 until array.length()).map { array.optString(it).trim() }
        }.getOrNull()
    }

    private fun toLrc(lines: List<TimedLine>): String = lines.joinToString("\n") { line ->
        val totalSeconds = (line.startMs / 1000L).coerceAtLeast(0L)
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        val centis = ((line.startMs % 1000L) / 10L).coerceIn(0L, 99L)
        "[%02d:%02d.%02d] %s".format(Locale.ROOT, minutes, seconds, centis, line.text)
    }

    private fun String.blankWords(): Int = count { it.isLetterOrDigit() }

    private fun String.endsSentence(): Boolean = lastOrNull() in setOf('.', '!', '?', '…', '。', '！', '？')

    private val LeadingMarkers = Regex("""^\s*(>>|►|▶|[-–—]\s)+""")
    private val MusicNote = Regex("""[♪♫♬♩]+""")
    private val SpeakerPrefix = Regex("""^\s*[A-Z][\p{L} .'-]{1,20}:\s+""")
    private val NoiseTag = Regex("""[\[(（]([^\])）]{1,30})[\])）]""")
    private val NoiseWords = setOf(
        "music", "applause", "laughter", "laughs", "instrumental", "intro", "outro", "silence",
        "sound", "noise", "cheering", "audience", "nhạc", "vỗ tay", "im lặng",
    )

    private const val MinLines = 4
    private const val MaxLines = 350
    private const val CleanChunk = 60
    private const val MaxCleanChunks = 5
    private const val MaxLineChars = 84
    private const val SplitAtChars = 58
    private const val MergeGapMs = 900L
    private const val MissRetryMs = 10 * 60_000L
}
