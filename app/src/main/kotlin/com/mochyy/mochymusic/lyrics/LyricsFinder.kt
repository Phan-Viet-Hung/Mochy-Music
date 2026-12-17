// LyricsFinder.kt
//
// The lyricist's outside knowledge: it looks the song up online by its title first, and when the title finds nothing
// (or the recording turns out to be a remix / mashup of other songs) it asks the chat model to name the song sung in a
// few heard lines, then aligns the official lyric lines to the recording's own heard clock.

package com.mochyy.mochymusic.lyrics

import android.util.LruCache
import com.mochyy.mochymusic.api.OpenRouterService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** A heard word with the time the recording gave it. Shared by the listener and the lyric aligner. */
internal class HeardWord(val text: String, var startMs: Long, var endMs: Long)

/** One heard sung line: the words the transcriber grouped together at a pause. */
internal class HeardLine(val words: List<HeardWord>) {
    val text: String get() = words.joinToString(" ") { it.text }
    val startMs: Long get() = words.first().startMs
    val endMs: Long get() = words.last().endMs
}

/** The official words of one original song, split exactly into its own lines. */
internal data class CanonicalSong(
    val title: String,
    val artist: String,
    val lines: List<String>,
    val durationSec: Int = 0,
)

internal object LyricsFinder {
    private const val MatchThreshold = 0.6f
    private const val ReuseThreshold = 0.72f
    // a word is never shorter than this, so a word timed line always sweeps
    private const val MinWordMs = 60L

    private val AllowedPunct = charArrayOf(
        '.', ',', '!', '?', '\'', '"', '’', '‘', '“', '”', '…', '-', '–', '—', ':', ';', '/', '&', '(', ')',
    )

    private val TimestampTag = Regex("""\[\d{1,3}:\d{2}(?:[.:]\d{1,3})?]""")
    private val RichTimestampTag = Regex("""<\d{1,3}:\d{2}(?:[.:]\d{1,3})?>""")
    private val SectionTag = Regex("""^\s*\[[^]]{1,50}]\s*$""")
    private val InlineTag = Regex("""\[[^]]{1,50}]""")
    private val RepeatNote = Regex(
        """\(\s*(?:x|×)?\s*\d{1,2}\s*(?:lần|l)?\s*\)|(?:\s|^)(?:x|×)\s*\d{1,2}(?:\s|$)""",
        RegexOption.IGNORE_CASE,
    )
    private val CreditNote = Regex(
        """\(\s*(?:feat\.?|ft\.?|official|lyrics?|audio|video|mv|prod\.?|prod by|ver\.?|version|remix|cover)[^)]{0,60}\)""",
        RegexOption.IGNORE_CASE,
    )
    private val NonLyricLine = Regex(
        """^\s*[\[(]?\s*(?:intro|outro|verse|chorus|pre[- ]?chorus|bridge|hook|refrain|instrumental|solo|interlude|break|drop|điệp khúc|mở đầu|kết thúc|dạo)\b[^\])]*[\])]?\s*$""",
        RegexOption.IGNORE_CASE,
    )

    private val http by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .build()
    }

    // title searches repeat across the song's sections, so the last answers are kept in memory only
    private val titleCache = LruCache<String, List<CanonicalSong>>(32)

    // ---------------------------------------------------------------------------------------------------------------
    // text cleaning: only the sung words, keeping the original line breaks and punctuation
    // ---------------------------------------------------------------------------------------------------------------

    /** Strips emoji, decorative symbols and formatting marks; keeps letters, digits and ordinary punctuation. */
    fun tidyText(raw: String): String {
        val normalized = Normalizer.normalize(raw, Normalizer.Form.NFC)
        val sb = StringBuilder(normalized.length)
        for (ch in normalized) {
            when {
                ch.isLetterOrDigit() -> sb.append(ch)
                ch.isWhitespace() -> sb.append(' ')
                ch in AllowedPunct -> sb.append(ch)
            }
        }
        return sb.toString().replace(Regex("\\s+"), " ").trim()
    }

    /** One official lyric line: no [tags], no (x2) or (feat. ...), no emoji, no section headings. */
    fun cleanLyricLine(raw: String): String {
        var text = raw.replace('\u00A0', ' ').trim()
        if (text.isEmpty()) return ""
        if (SectionTag.matches(text)) return ""
        text = TimestampTag.replace(text, " ")
        text = RichTimestampTag.replace(text, "")
        if (NonLyricLine.matches(text)) return ""
        text = InlineTag.replace(text, " ")
        text = CreditNote.replace(text, " ")
        text = RepeatNote.replace(text, " ")
        text = tidyText(text)
        while (text.startsWith("-") || text.startsWith("–") || text.startsWith("—")) text = text.drop(1).trim()
        if (text.none { it.isLetterOrDigit() }) return ""
        return text
    }

    /** Parses plain or LRC lyrics into the song's own lines, in order, trimmed of noise. */
    fun parseLyrics(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        val text = raw.replace("\r\n", "\n").replace('\r', '\n')
        val out = ArrayList<String>()
        for (line in text.lines()) {
            val cleaned = cleanLyricLine(line)
            if (cleaned.isNotEmpty()) out += cleaned
        }
        return out
    }

    /** The provider lyrics already found for this song, cleaned into a canonical song. */
    fun fromProviderLyrics(raw: String?, title: String, artist: String): CanonicalSong? {
        val lines = parseLyrics(raw.orEmpty())
        if (lines.size < 2) return null
        return CanonicalSong(title, artist, lines)
    }

    // ---------------------------------------------------------------------------------------------------------------
    // token comparison
    // ---------------------------------------------------------------------------------------------------------------

    private fun stripMarks(text: String): String {
        val decomposed = Normalizer.normalize(text, Normalizer.Form.NFD)
        return decomposed.replace(Regex("\\p{M}+"), "").replace('đ', 'd').replace('Đ', 'D')
    }

    private fun normTokens(text: String): List<String> = stripMarks(text)
        .lowercase(Locale.ROOT)
        .replace(Regex("[^\\p{L}\\p{N}\\s]"), " ")
        .split(Regex("\\s+"))
        .filter { it.isNotEmpty() }

    private fun normToken(text: String): String = normTokens(text).joinToString("")

    private fun diceScore(a: String, b: String): Float {
        val x = normTokens(a).toSet()
        val y = normTokens(b).toSet()
        if (x.isEmpty() || y.isEmpty()) return 0f
        val common = x.count { it in y }
        return 2f * common / (x.size + y.size)
    }

    /**
     * How much of the shorter line is covered by the other. A heard line that only caught half of the sung line still
     * scores high enough to be matched, while two different lines share too few words to pass.
     */
    fun lineScore(a: String, b: String): Float {
        val x = normTokens(a).toSet()
        val y = normTokens(b).toSet()
        if (x.isEmpty() || y.isEmpty()) return 0f
        val small = min(x.size, y.size)
        val common = x.count { it in y }
        if (small == 1) return if (common == 1 && max(x.size, y.size) <= 4) 0.5f else 0f
        if (common < 2) return 0f
        if (small >= 4 && common < 3) return 0f
        return common.toFloat() / small
    }

    /** Whether one heard line belongs to the canonical song (it matches some official line closely). */
    fun matchesSongLine(heard: String, song: CanonicalSong): Boolean {
        if (normTokens(heard).size < 2) return false
        return song.lines.any { lineScore(heard, it) >= MatchThreshold }
    }

    /** Fraction of probe lines that find a matching official line in [song]. */
    fun probeScore(song: CanonicalSong, probes: List<String>): Float {
        if (probes.isEmpty() || song.lines.isEmpty()) return 0f
        val usable = probes.filter { normTokens(it).size >= 2 }
        if (usable.isEmpty()) return 0f
        val matched = usable.count { probe -> song.lines.any { lineScore(probe, it) >= MatchThreshold } }
        return matched.toFloat() / usable.size
    }

    // ---------------------------------------------------------------------------------------------------------------
    // online canonical lyrics: LRCLIB by title, LRCLIB by phrase, and the chat model naming the original song
    // ---------------------------------------------------------------------------------------------------------------

    /** Official lyrics searched by the library's own title and artist first. */
    suspend fun searchByTitle(title: String, artist: String, durationSec: Int): List<CanonicalSong> {
        val cleanTitle = title.trim()
        if (cleanTitle.isBlank()) return emptyList()
        val cacheKey = "$cleanTitle|${artist.trim()}|$durationSec"
        titleCache.get(cacheKey)?.let { return it }
        val raw = ArrayList<CanonicalSong>()
        raw += lrclibSearch(mapOf("track_name" to cleanTitle, "artist_name" to artist.trim()))
        if (raw.size < 2) {
            raw += lrclibSearch(mapOf("q" to listOf(cleanTitle, artist.trim()).filter { it.isNotBlank() }.joinToString(" ")))
        }
        val distinct = raw.distinctBy { "${it.title.lowercase(Locale.ROOT)}|${it.artist.lowercase(Locale.ROOT)}|${it.lines.firstOrNull().orEmpty()}" }
        val ranked = distinct.map { it to rankCandidate(it, cleanTitle, artist, durationSec) }
            .filter { it.second > 0.6f }
            .sortedByDescending { it.second }
            .take(5)
            .map { it.first }
        if (ranked.isNotEmpty()) titleCache.put(cacheKey, ranked)
        return ranked
    }

    /** LRCLIB queried with the heard phrase itself; the caller still validates the lines against the audio. */
    suspend fun searchByPhrase(phrase: String): List<CanonicalSong> {
        val query = phrase.trim().take(180)
        if (query.length < 8) return emptyList()
        return lrclibSearch(mapOf("q" to query))
    }

    private fun rankCandidate(song: CanonicalSong, title: String, artist: String, durationSec: Int): Float {
        val titleDice = diceScore(title, song.title)
        val titleContains = song.title.isNotBlank() && title.isNotBlank() &&
            (song.title.contains(title, ignoreCase = true) || title.contains(song.title, ignoreCase = true))
        if (titleDice < 0.34f && !titleContains) return 0f
        val artistDice = if (artist.isBlank() || song.artist.isBlank()) 0f else diceScore(artist, song.artist)
        var score = titleDice * 3f + artistDice * 1.5f
        if (durationSec > 0 && song.durationSec > 0) {
            val diff = abs(durationSec - song.durationSec)
            score += when {
                diff <= 10 -> 1.2f
                diff <= 30 -> 0.6f
                diff <= 90 -> 0.2f
                diff > 180 -> -0.8f
                else -> 0f
            }
        }
        return score
    }

    private suspend fun lrclibSearch(params: Map<String, String>): List<CanonicalSong> {
        val base = "https://lrclib.net/api/search".toHttpUrlOrNull() ?: return emptyList()
        val url = base.newBuilder().apply {
            for ((key, value) in params) if (value.isNotBlank()) addQueryParameter(key, value)
        }.build()
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "MochyMusic/10.3 (https://github.com/Phan-Viet-Hung/Mochy-Music)")
            .get()
            .build()
        val body = httpGetCancellable(request) ?: return emptyList()
        val array = runCatching { JSONArray(body) }.getOrNull() ?: return emptyList()
        val out = ArrayList<CanonicalSong>()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            if (item.optBoolean("instrumental", false)) continue
            val synced = item.optString("syncedLyrics").let { if (it.isBlank() || it == "null") "" else it }
            val plain = item.optString("plainLyrics").let { if (it.isBlank() || it == "null") "" else it }
            val lines = parseLyrics(synced.ifBlank { plain })
            if (lines.isEmpty()) continue
            out += CanonicalSong(
                title = item.optString("trackName").ifBlank { item.optString("name") },
                artist = item.optString("artistName"),
                lines = lines,
                durationSec = item.optDouble("duration", 0.0).toInt(),
            )
        }
        return out
    }

    // the lookup is cancellable as well, so stopping the lyricist aborts a slow network search instead of waiting it out
    private suspend fun httpGetCancellable(request: Request): String? = suspendCancellableCoroutine { cont ->
        val call = http.newCall(request)
        cont.invokeOnCancellation { runCatching { call.cancel() } }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resume(null)
            }

            override fun onResponse(call: Call, response: Response) {
                val body = runCatching {
                    response.use { r -> if (r.isSuccessful) r.body?.string() else null }
                }.getOrNull()
                if (cont.isActive) cont.resume(body)
            }
        })
    }

    /**
     * Asks the chat model which original song the heard lines come from and for its official lyrics, optionally with
     * the provider's web search. The model's answer is then verified against the heard lines; a title it names is
     * looked up in LRCLIB too, and whichever copy fits the audio better is returned.
     */
    suspend fun identifyByPhrase(
        heardLines: List<String>,
        titleHint: String,
        artistHint: String,
        apiKey: String,
        baseUrl: String,
        model: String,
        webSearch: Boolean,
    ): CanonicalSong? {
        val probes = heardLines.map { it.trim() }.filter { it.isNotBlank() }.take(5)
        if (probes.isEmpty()) return null
        val system = """
            Bạn là chuyên gia tìm lời bài hát gốc. Bạn nhận được vài dòng lời được nhận dạng tự động từ giọng hát (có thể bị nghe nhầm chữ) của một bài hát, có thể là bản gốc, bản remix hoặc một đoạn trong mashup.
            Hãy xác định bài hát gốc của đoạn lời này (tìm kiếm trên mạng nếu có thể) và trả về DUY NHẤT một đối tượng JSON:
            {"found":true,"title":"tên bài hát gốc","artist":"tên ca sĩ","lyrics":"toàn bộ lời chính thức của bài gốc, mỗi câu một dòng, ngắt dòng đúng như lời gốc"}
            Quy tắc:
            - Chỉ dùng lời chính thức của đúng bài gốc đó, không tự sáng tác, không dịch, không đổi ngôn ngữ.
            - Trong "lyrics" chỉ có lời hát: không tiêu đề, không nhãn [Chorus] [Verse], không (x2), không cảm xúc, không emoji hay biểu tượng.
            - Giữ nguyên cách ngắt câu, ngắt dòng của lời gốc.
            - Nếu không xác định chắc chắn bài gốc hoặc không biết lời chính thức, trả về {"found":false}.
        """.trimIndent()
        val user = buildString {
            val hint = listOf(titleHint, artistHint).filter { it.isNotBlank() }.joinToString(" — ")
            if (hint.isNotBlank()) appendLine("Tên hiển thị trong thư viện (có thể không phải bài gốc): $hint")
            appendLine("Các dòng đã nghe:")
            probes.forEach { appendLine(it) }
        }.trim()
        val raw = withTimeoutOrNull(70_000L) {
            try {
                OpenRouterService.complete(
                    systemPrompt = system,
                    userPrompt = user,
                    apiKey = apiKey,
                    baseUrl = baseUrl,
                    model = model,
                    maxTokens = 3_000,
                    temperature = 0.1,
                    webSearch = webSearch,
                ).getOrNull()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
        } ?: return null
        val jsonText = raw.trim().let { text ->
            val start = text.indexOf('{')
            val end = text.lastIndexOf('}')
            if (start >= 0 && end > start) text.substring(start, end + 1) else text
        }
        val json = runCatching { JSONObject(jsonText) }.getOrNull() ?: return null
        if (!json.optBoolean("found", true)) return null
        val title = json.optString("title").trim().takeIf { it.isNotBlank() && it != "null" }.orEmpty()
        val artist = json.optString("artist").trim().takeIf { it.isNotBlank() && it != "null" }.orEmpty()
        val modelLines = parseLyrics(json.optString("lyrics"))
        val candidates = ArrayList<CanonicalSong>()
        if (title.isNotBlank()) candidates += searchByTitle(title, artist, 0)
        if (modelLines.size >= 2) candidates += CanonicalSong(title, artist, modelLines)
        val best = candidates.maxByOrNull { probeScore(it, probes) } ?: return null
        return best.takeIf { probeScore(it, probes) >= 0.5f && it.lines.isNotEmpty() }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // aligning the official lines to the recording's own heard clock
    // ---------------------------------------------------------------------------------------------------------------

    /**
     * Maps the canonical lines that are really sung in [heard] onto the recording's line spans, in the recording's own
     * order and with the official line breaks. Lines of another song or lines the official version does not have
     * cannot be forced in; when too little of the section matches, null is returned so the caller keeps the heard
     * words instead of dropping them.
     */
    fun alignSection(song: CanonicalSong, heard: List<HeardLine>): List<List<HeardWord>>? {
        val canon = song.lines
        if (heard.isEmpty() || canon.isEmpty()) return null
        val n = heard.size
        val m = canon.size
        val scores = Array(n) { i -> FloatArray(m) { j -> lineScore(heard[i].text, canon[j]) } }

        // weighted longest common subsequence over line pairs: a canonical line and a heard line can pair once, both
        // sides may be skipped, and the order of the official lines is never changed
        val dp = Array(n + 1) { FloatArray(m + 1) }
        val trace = Array(n + 1) { ByteArray(m + 1) }
        for (i in 1..n) {
            for (j in 1..m) {
                var best = dp[i - 1][j]
                var choice: Byte = 1 // skip heard line
                if (dp[i][j - 1] > best) {
                    best = dp[i][j - 1]
                    choice = 2 // skip canonical line
                }
                val score = scores[i - 1][j - 1]
                if (score >= MatchThreshold) {
                    val matched = dp[i - 1][j - 1] + score
                    if (matched > best) {
                        best = matched
                        choice = 3
                    }
                }
                dp[i][j] = best
                trace[i][j] = choice
            }
        }
        val match = IntArray(n) { -1 }
        var i = n
        var j = m
        while (i > 0 && j > 0) {
            when (trace[i][j].toInt()) {
                3 -> {
                    match[i - 1] = j - 1
                    i--
                    j--
                }
                1 -> i--
                else -> j--
            }
        }
        var matchedCount = match.count { it >= 0 }

        // a pause inside one official line can make the transcriber answer it as two heard lines: if a neighbouring
        // unmatched fragment is made of words from that same official line, fold it into the line instead of leaving
        // a duplicate or a stray extra row
        if (matchedCount > 0) {
            for (k in 0 until n) {
                if (match[k] >= 0) continue
                val tokens = normTokens(heard[k].text)
                if (tokens.size < 2) continue
                val prev = (k - 1 downTo max(0, k - 2)).firstOrNull { match[it] >= 0 }
                val next = ((k + 1)..min(n - 1, k + 2)).firstOrNull { match[it] >= 0 }
                val prevIndex = prev?.let { match[it] }
                val nextIndex = next?.let { match[it] }
                val prevScore = if (prev != null && prevIndex != null &&
                    heard[k].startMs - heard[prev].endMs <= 1_600L
                ) coverageInLine(heard[k].text, canon[prevIndex]) else 0f
                val nextScore = if (next != null && nextIndex != null &&
                    heard[next].startMs - heard[k].endMs <= 1_600L
                ) coverageInLine(heard[k].text, canon[nextIndex!!]) else 0f
                if (prevScore >= 0.6f && prevScore >= nextScore) {
                    match[k] = prevIndex!!
                } else if (nextScore >= 0.6f) {
                    match[k] = nextIndex!!
                }
            }
            matchedCount = match.count { it >= 0 }
        }

        // a chorus repeated in a remix beyond the official copy already used: reuse the same official line only on a
        // strong match, in the recording's order
        if (matchedCount >= 2) {
            for (k in 0 until n) {
                if (match[k] >= 0) continue
                if (normTokens(heard[k].text).size < 3) continue
                var bestJ = -1
                var bestScore = ReuseThreshold
                for (c in 0 until m) {
                    val score = scores[k][c]
                    if (score > bestScore) {
                        bestScore = score
                        bestJ = c
                    }
                }
                if (bestJ >= 0) {
                    match[k] = bestJ
                    matchedCount++
                }
            }
        }
        if (matchedCount < min(n, 2)) return null
        if (n >= 5 && matchedCount * 10 < n * 4) return null

        // only official lines are written: unmatched heard lines are ad-libs, noise or words from another song and
        // must not be inserted between the original lines in the wrong order
        val groups = ArrayList<SectionGroup>()
        for (k in 0 until n) {
            val canonIndex = match[k]
            if (canonIndex < 0) continue
            val last = groups.lastOrNull()
            if (last != null && last.canonIndex == canonIndex) {
                last.heard += heard[k]
            } else {
                groups += SectionGroup(canonIndex, heard[k])
            }
        }

        val out = ArrayList<List<HeardWord>>(groups.size)
        for (group in groups) {
            val first = group.heard.first()
            val last = group.heard.last()
            val words = ArrayList<HeardWord>()
            for (line in group.heard) words += line.words
            val timed = timeCanonicalLine(canon[group.canonIndex], words, first.startMs, last.endMs)
            if (timed.isNotEmpty()) out += timed
        }
        return refineTiming(out).takeIf { it.isNotEmpty() }
    }

    private fun coverageInLine(heard: String, canonLine: String): Float {
        val h = normTokens(heard)
        if (h.isEmpty()) return 0f
        val c = normTokens(canonLine).toSet()
        if (c.isEmpty()) return 0f
        return h.count { it in c }.toFloat() / h.size
    }

    private class SectionGroup(val canonIndex: Int, first: HeardLine) {
        val heard = ArrayList<HeardLine>().apply { add(first) }
    }

    /**
     * Puts the official words of one line on the heard words: words that were heard in both versions keep their real
     * heard times as anchors, the words between anchors share the gap by length, and a line whose words do not line up
     * at all is spread over the line's heard span.
     */
    private fun timeCanonicalLine(
        text: String,
        heard: List<HeardWord>,
        fromMs: Long,
        toMs: Long,
    ): List<HeardWord> {
        val words = text.split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.isEmpty()) return emptyList()
        val safeFrom = fromMs.coerceAtLeast(0L)
        val safeTo = toMs.coerceAtLeast(safeFrom)
        val anchors = lcsAnchors(words.map { normToken(it) }, heard.map { normToken(it.text) })
        val out = ArrayList<HeardWord>(words.size)
        var prevEnd = safeFrom
        var cursor = 0
        while (cursor < words.size) {
            val anchor = anchors[cursor]
            if (anchor != null) {
                val hw = heard[anchor]
                val start = hw.startMs.coerceIn(safeFrom, safeTo)
                val end = max(hw.endMs, start + MinWordMs).coerceAtMost(max(safeTo, start + MinWordMs))
                out += HeardWord(words[cursor], max(start, 0L), end)
                prevEnd = end
                cursor++
            } else {
                var next = cursor
                while (next < words.size && anchors[next] == null) next++
                val run = words.subList(cursor, next)
                val runStart = prevEnd.coerceIn(safeFrom, max(safeTo, safeFrom))
                val runEnd = if (next < words.size) {
                    val nextStart = heard[anchors[next]!!].startMs
                    max(nextStart, runStart + run.size * 40L)
                } else {
                    max(safeTo, runStart + run.size * 40L)
                }
                val totalChars = run.sumOf { it.length }.coerceAtLeast(1)
                var at = runStart
                val span = (runEnd - runStart).coerceAtLeast(run.size * MinWordMs)
                for (word in run) {
                    val share = word.length.toFloat() / totalChars
                    val end = (at + (span * share).toLong()).coerceAtLeast(at + MinWordMs)
                    out += HeardWord(word, at, end)
                    at = end
                }
                prevEnd = at
                cursor = next
            }
        }
        return out
    }

    /** Indices of the longest common subsequence of normalised words: canon index -> heard index. */
    private fun lcsAnchors(canon: List<String>, heard: List<String>): Map<Int, Int> {
        val n = canon.size
        val m = heard.size
        if (n == 0 || m == 0) return emptyMap()
        val dp = Array(n + 1) { IntArray(m + 1) }
        for (i in 1..n) {
            for (j in 1..m) {
                dp[i][j] = if (canon[i - 1].isNotEmpty() && canon[i - 1] == heard[j - 1]) {
                    dp[i - 1][j - 1] + 1
                } else {
                    max(dp[i - 1][j], dp[i][j - 1])
                }
            }
        }
        val result = HashMap<Int, Int>()
        var i = n
        var j = m
        while (i > 0 && j > 0) {
            if (canon[i - 1].isNotEmpty() && canon[i - 1] == heard[j - 1]) {
                result[i - 1] = j - 1
                i--
                j--
            } else if (dp[i - 1][j] >= dp[i][j - 1]) {
                i--
            } else {
                j--
            }
        }
        return result
    }

    /** Keeps every word and line moving forward in time, with no word shorter than the sweep needs. */
    fun normalizeTiming(lines: List<List<HeardWord>>): List<List<HeardWord>> {
        var previousStart = Long.MIN_VALUE / 4
        val out = ArrayList<List<HeardWord>>(lines.size)
        for (line in lines) {
            val kept = ArrayList<HeardWord>(line.size)
            for (word in line) {
                val start = max(word.startMs.coerceAtLeast(0L), previousStart + 30L)
                val end = max(word.endMs, start + MinWordMs)
                kept += HeardWord(word.text, start, end)
                previousStart = start
            }
            if (kept.isNotEmpty()) out += kept
        }
        return out
    }

    /** Repeats the timing check until the layout stops changing, for the final "matches words and clock" pass. */
    fun refineTiming(lines: List<List<HeardWord>>): List<List<HeardWord>> {
        var current = normalizeTiming(lines)
        repeat(3) {
            val next = normalizeTiming(current)
            if (signature(next) == signature(current)) return current
            current = next
        }
        return current
    }

    private fun signature(lines: List<List<HeardWord>>): String =
        lines.joinToString("\n") { line -> line.joinToString("|") { "${it.text}@${it.startMs}-${it.endMs}" } }
}
