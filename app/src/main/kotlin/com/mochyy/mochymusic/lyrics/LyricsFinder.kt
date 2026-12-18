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
    // a heard line and an official line are the same line at this much order aware overlap; a stricter bar is used
    // when deciding whether a stretch belongs to another song, so two different songs are not merged by a shared phrase
    private const val MatchThreshold = 0.6f
    private const val MixMatchThreshold = 0.72f
    private const val ReuseThreshold = 0.78f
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
    // library titles are often a video title, not a song title: pull the real name out before searching for lyrics
    // ---------------------------------------------------------------------------------------------------------------

    // words a video title puts around the song name; only ever stripped from the end of a candidate, so a real title
    // that happens to contain one of them ("Hot Girl", "Nhạc Trịnh") keeps its words
    private val TrailingJunk = setOf(
        "official", "officially", "video", "music", "lyric", "lyrics", "audio", "mv", "m/v", "visualizer",
        "visualiser", "remix", "remixed", "mashup", "mix", "nonstop", "medley", "full", "list", "playlist",
        "album", "nightcore", "sped", "speed", "slowed", "reverb", "cover", "karaoke", "beat", "instrumental",
        "prod", "feat", "ft", "version", "ver", "edit", "8d", "bass", "boosted", "live", "acoustic", "demo",
        "tiktok", "trend", "vietsub", "engsub", "sub", "hd", "4k", "1080p", "remake", "extended", "edit",
        "liên", "khúc", "tuyển", "tập", "tuyen", "tap", "lien", "khuc", "nhạc", "nhac", "hay", "mới", "moi",
        "hot", "trending", "viral", "top",
    )
    private val NumberedPrefix = Regex("""^\s*(?:part|phần|phan|track|vol\.?|volume|ep\.?|#)\s*\d{1,3}\s*[-–—:.|]?\s*""", RegexOption.IGNORE_CASE)
    private val SongNamePrefix = Regex("""(?:song\s*name|tên\s*bài|ten\s*bai|bài\s*hát|bai\s*hat)\s*[:：]\s*""", RegexOption.IGNORE_CASE)
    private val BracketGroup = Regex("""[\[\(\{]([^\]\)\}]{1,90})[\]\)\}]""")
    private val TitleSeparator = Regex("""\s*[|»•]+\s*|\s+//+\s+|\s+[–—]\s+|\s+-\s+""")
    private val VietnameseMark = Regex("""[ăâđêôơưĂÂĐÊÔƠƯàảãáạằẳẵắặầẩẫấậèẻẽéẹềểễếệìỉĩíịòỏõóọồổỗốộờởỡớợùủũúụừửữứựỳỷỹýỵ]""")

    /** Whether the text is Vietnamese (it carries the marks only Vietnamese uses). */
    fun looksVietnamese(text: String): Boolean = VietnameseMark.containsMatchIn(Normalizer.normalize(text, Normalizer.Form.NFC))

    /**
     * The song names a library title can really be, most likely first. A video title like
     * `List Nhạc Remix 2024 | Nơi Này Có Anh (Official MV) - Sơn Tùng` yields "Nơi Này Có Anh", "Nơi Này Có Anh
     * Official MV", the whole title, and so on, so a title search can still reach the original song.
     */
    fun titleCandidates(title: String, artist: String): List<String> {
        val base = tidyText(title)
        if (base.isBlank()) return emptyList()
        val out = LinkedHashSet<String>()

        fun add(raw: String) {
            var text = tidyText(SongNamePrefix.replace(raw, " "))
            text = NumberedPrefix.replace(text, " ")
            text = stripTrailingJunk(text)
            if (text.length >= 2) out += text
        }

        add(base)
        for (piece in base.split(TitleSeparator)) add(piece)
        for (match in BracketGroup.findAll(base)) add(match.groupValues[1])
        SongNamePrefix.find(base)?.let { add(base.substring(it.range.last + 1)) }
        // the artist is often repeated at the front of a video title, so the rest of it is also worth a try
        val artistName = tidyText(artist)
        if (artistName.length >= 3) {
            for (piece in base.split(TitleSeparator)) {
                if (piece.contains(artistName, ignoreCase = true) && piece.length > artistName.length + 2) {
                    add(piece.replace(artistName, " ", ignoreCase = true))
                }
            }
        }
        return out.filter { it.isNotBlank() }.distinct().take(6)
    }

    private fun stripTrailingJunk(raw: String): String {
        var text = raw.trim().trim('-', '–', '—', '|', ':', '.', ',', '!', '?').trim()
        var changed = true
        while (changed) {
            changed = false
            val words = text.split(Regex("\\s+")).filter { it.isNotBlank() }
            if (words.size <= 1) break
            val last = words.last().lowercase(Locale.ROOT).trim('.', ',', '!', '?', ':', ';', '-', '–', '—')
            val isYear = last.length == 4 && last.all { it.isDigit() }
            if (last in TrailingJunk || isYear) {
                text = words.dropLast(1).joinToString(" ").trim()
                changed = true
            }
        }
        return text
    }

    /** Whether [song] is the song the library title names (the title is one of its cleaned candidates). */
    fun titleMatches(song: CanonicalSong, title: String): Boolean {
        val wanted = titleCandidates(title, song.artist).map { normToken(it) }.filter { it.isNotEmpty() }.toSet()
        val got = normToken(song.title)
        if (got.isEmpty() || wanted.isEmpty()) return false
        return got in wanted
    }

    // ---------------------------------------------------------------------------------------------------------------
    // scripts and languages: a mashup changes language mid-song, and a model can answer a Vietnamese line in Chinese
    // ---------------------------------------------------------------------------------------------------------------

    /** The writing system a text is mostly in: "latin", "han", "kana", "hangul", "cyrillic", "thai", "arabic". */
    fun scriptFamily(text: String): String {
        var han = 0
        var kana = 0
        var hangul = 0
        var cyrillic = 0
        var thai = 0
        var arabic = 0
        var latin = 0
        for (ch in text) {
            when (Character.UnicodeScript.of(ch.code)) {
                Character.UnicodeScript.HAN -> han++
                Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA -> kana++
                Character.UnicodeScript.HANGUL -> hangul++
                Character.UnicodeScript.CYRILLIC -> cyrillic++
                Character.UnicodeScript.THAI -> thai++
                Character.UnicodeScript.ARABIC -> arabic++
                Character.UnicodeScript.LATIN -> latin++
                else -> {}
            }
        }
        val best = listOf(
            "han" to han, "kana" to kana, "hangul" to hangul, "cyrillic" to cyrillic,
            "thai" to thai, "arabic" to arabic, "latin" to latin,
        ).maxByOrNull { it.second } ?: return "other"
        if (best.second == 0) return "other"
        // japanese mixes kanji and kana, so kana wins the label
        if (best.first == "han" && kana > 0) return "kana"
        return best.first
    }

    /** The writing system a language is written in, for comparing a chunk with the song it should belong to. */
    fun scriptOfLanguage(language: String?): String? = when (language?.lowercase(Locale.ROOT)?.substringBefore('-')) {
        "vi", "en", "fr", "es", "pt", "de", "it", "id", "ms", "tl", "tr" -> "latin"
        "zh", "yue" -> "han"
        "ja" -> "kana"
        "ko" -> "hangul"
        "ru", "uk", "bg", "sr", "mk" -> "cyrillic"
        "th" -> "thai"
        "ar", "fa", "ur" -> "arabic"
        else -> null
    }

    /**
     * The language a song is most likely sung in, read from its title, artist and album: Vietnamese when the marks
     * are there, otherwise the language of an unmistakable script. Latin script returns null because English, Spanish
     * and unmarked Vietnamese cannot be told apart, and a wrong forced language is worse than auto detection.
     */
    fun languageHint(vararg texts: String): String? {
        val joined = texts.filter { it.isNotBlank() }.joinToString(" ")
        if (joined.isBlank()) return null
        if (looksVietnamese(joined)) return "vi"
        return when (scriptFamily(joined)) {
            "han" -> "zh"
            "kana" -> "ja"
            "hangul" -> "ko"
            "cyrillic" -> "ru"
            "thai" -> "th"
            "arabic" -> "ar"
            else -> null
        }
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
     * How much of the shorter line is covered by the other, in the right order. The word sequence is compared as a
     * longest common subsequence, so "anh yêu em" and "em yêu anh" score near zero instead of a perfect set overlap,
     * while a line the transcriber only partly caught still scores high. The dice part keeps two lines that merely
     * share a few common words from passing.
     */
    fun lineScore(a: String, b: String): Float {
        val x = normTokens(a)
        val y = normTokens(b)
        if (x.isEmpty() || y.isEmpty()) return 0f
        val small = min(x.size, y.size)
        val common = lcsLength(x, y)
        if (small == 1) return if (common == 1 && max(x.size, y.size) <= 4) 0.5f else 0f
        if (common < 2) return 0f
        if (small >= 4 && common < 3) return 0f
        val coverage = common.toFloat() / small
        val dice = 2f * common / (x.size + y.size)
        return 0.65f * coverage + 0.35f * dice
    }

    /** Length of the longest common subsequence of two word lists: the words in order, gaps allowed. */
    private fun lcsLength(a: List<String>, b: List<String>): Int {
        if (a.isEmpty() || b.isEmpty()) return 0
        var prev = IntArray(b.size + 1)
        var current = IntArray(b.size + 1)
        for (i in 1..a.size) {
            for (j in 1..b.size) {
                current[j] = if (a[i - 1] == b[j - 1]) prev[j - 1] + 1 else max(prev[j], current[j - 1])
            }
            val swap = prev
            prev = current
            current = swap
            java.util.Arrays.fill(current, 0)
        }
        return prev[b.size]
    }

    /** Whether one heard line belongs to the canonical song (it matches some official line closely). */
    fun matchesSongLine(heard: String, song: CanonicalSong): Boolean {
        if (normTokens(heard).size < 2) return false
        return song.lines.any { lineScore(heard, it) >= MixMatchThreshold }
    }

    /** How many probe lines find a matching official line in [song]. */
    fun probeMatches(song: CanonicalSong, probes: List<String>): Int {
        if (probes.isEmpty() || song.lines.isEmpty()) return 0
        val usable = probes.filter { normTokens(it).size >= 2 }
        if (usable.isEmpty()) return 0
        return usable.count { probe -> song.lines.any { lineScore(probe, it) >= MatchThreshold } }
    }

    /** Fraction of probe lines that find a matching official line in [song]. */
    fun probeScore(song: CanonicalSong, probes: List<String>): Float {
        if (probes.isEmpty() || song.lines.isEmpty()) return 0f
        val usable = probes.filter { normTokens(it).size >= 2 }
        if (usable.isEmpty()) return 0f
        return probeMatches(song, probes).toFloat() / usable.size
    }

    // ---------------------------------------------------------------------------------------------------------------
    // online canonical lyrics: LRCLIB by the cleaned title, and the chat model naming the original song
    // ---------------------------------------------------------------------------------------------------------------

    /**
     * Official lyrics searched by the library's title. The title is first stripped of a video title's extra words
     * ("Official MV", "Remix", "Part 12", a year, the channel), and each candidate name is tried in turn.
     *
     * LRCLIB's full text parameter (`q`) only searches title and artist metadata, never the lyric text, so a heard
     * line is never sent here; finding a song from its words is the chat model's job in [identifyByPhrase].
     */
    suspend fun searchByTitle(title: String, artist: String, durationSec: Int): List<CanonicalSong> {
        val cleanTitle = title.trim()
        if (cleanTitle.isBlank()) return emptyList()
        val cacheKey = "$cleanTitle|${artist.trim()}|$durationSec"
        titleCache.get(cacheKey)?.let { return it }
        val scored = LinkedHashMap<String, Pair<CanonicalSong, Float>>()
        for (candidate in titleCandidates(title, artist).take(4)) {
            val byTitle = lrclibSearch(mapOf("track_name" to candidate, "artist_name" to artist.trim()))
            var found = byTitle
            if (found.isEmpty()) found = lrclibSearch(mapOf("track_name" to candidate))
            if (found.isEmpty() && artist.isNotBlank()) {
                found = lrclibSearch(mapOf("q" to "$candidate ${artist.trim()}".trim()))
            }
            for (song in found) {
                val key = "${song.title.lowercase(Locale.ROOT)}|${song.artist.lowercase(Locale.ROOT)}|${song.lines.firstOrNull().orEmpty()}"
                val score = rankCandidate(song, candidate, artist, durationSec)
                if (score <= 0f) continue
                val old = scored[key]
                if (old == null || score > old.second) scored[key] = song to score
            }
            // a strong title match is enough; no need to keep asking with the messier candidates
            if (scored.values.any { it.second >= 2f }) break
        }
        val ranked = scored.values
            .filter { it.second > 0.6f }
            .sortedByDescending { it.second }
            .take(5)
            .map { it.first }
        if (ranked.isNotEmpty()) titleCache.put(cacheKey, ranked)
        return ranked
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
     * Finds the original song sung in [heardLines] and its official words.
     *
     * The chat model is asked only to name the song first, a short answer that works the same on every provider and
     * cannot be refused for quoting a whole lyric. The name is then looked up in LRCLIB, and the found words are
     * checked against what was heard. Only when no source has the words is the model itself asked for them, and that
     * answer is checked just as strictly, so a made up verse never replaces the recording.
     */
    suspend fun identifyByPhrase(
        heardLines: List<String>,
        titleHint: String,
        artistHint: String,
        apiKey: String,
        baseUrl: String,
        model: String,
        webSearch: Boolean,
        durationSec: Int = 0,
    ): CanonicalSong? {
        val probes = heardLines.map { it.trim() }.filter { it.isNotBlank() }.take(5)
        if (probes.isEmpty()) return null

        // 1. name the song
        val named = identifySong(probes, titleHint, artistHint, apiKey, baseUrl, model, webSearch)
        if (named != null) {
            val (namedTitle, namedArtist) = named
            val found = searchByTitle(namedTitle, namedArtist, durationSec)
            val best = found.maxByOrNull { probeScore(it, probes) }
            if (best != null && probeMatches(best, probes) >= 1 &&
                (titleMatches(best, namedTitle) || probeScore(best, probes) >= 0.55f)
            ) return best
        }

        // 2. no lyrics source has the words: only a model that can actually search the web is allowed to write
        // them down, and the written words must match at least two heard lines and most of the probe lines. Without
        // web search (Groq and other plain chat providers) a model asked for official lyrics invents them, which is
        // worse than keeping the heard words, so that fallback is skipped
        if (!webSearch) return null
        val modelSong = askOfficialLyrics(
            probes = probes,
            titleHint = named?.first ?: titleHint,
            artistHint = named?.second ?: artistHint,
            apiKey = apiKey,
            baseUrl = baseUrl,
            model = model,
            webSearch = webSearch,
        ) ?: return null
        val needed = min(2, probes.size)
        return modelSong.takeIf {
            it.lines.size >= 2 && probeMatches(it, probes) >= needed && probeScore(it, probes) >= 0.6f
        }
    }

    /** The song title and artist the model names for a few heard lines, or null when it cannot tell. */
    private suspend fun identifySong(
        probes: List<String>,
        titleHint: String,
        artistHint: String,
        apiKey: String,
        baseUrl: String,
        model: String,
        webSearch: Boolean,
    ): Pair<String, String>? {
        val system = """
            Bạn là chuyên gia nhận diện bài hát. Bạn nhận được vài dòng lời được nhận dạng tự động từ giọng hát (có thể bị nghe nhầm chữ) của một bài hát, có thể là bản gốc, bản remix hoặc một đoạn trong mashup.
            Hãy xác định bài hát gốc của đoạn lời này. Trả về DUY NHẤT một đối tượng JSON, không thêm chữ nào khác:
            {"found":true,"title":"tên bài hát gốc","artist":"tên ca sĩ"}
            Quy tắc:
            - Chỉ nêu tên bài gốc, không giải thích, không viết lời.
            - Nếu không xác định chắc chắn bài gốc, trả về {"found":false}.
        """.trimIndent()
        val user = buildString {
            val hint = listOf(titleHint, artistHint).filter { it.isNotBlank() }.joinToString(" — ")
            if (hint.isNotBlank()) appendLine("Tên hiển thị trong thư viện (có thể không phải bài gốc): $hint")
            appendLine("Các dòng đã nghe:")
            probes.forEach { appendLine(it) }
        }.trim()
        val raw = complete(system, user, apiKey, baseUrl, model, maxTokens = 220, webSearch = webSearch) ?: return null
        val json = jsonObject(raw) ?: return null
        if (!json.optBoolean("found", true)) return null
        val title = json.optString("title").trim().takeIf { it.isNotBlank() && it != "null" }.orEmpty()
        val artist = json.optString("artist").trim().takeIf { it.isNotBlank() && it != "null" }.orEmpty()
        return title.takeIf { it.isNotBlank() }?.let { it to artist }
    }

    /** The model's own copy of the official words, used only when no lyrics source has the song. */
    private suspend fun askOfficialLyrics(
        probes: List<String>,
        titleHint: String,
        artistHint: String,
        apiKey: String,
        baseUrl: String,
        model: String,
        webSearch: Boolean,
    ): CanonicalSong? {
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
            if (hint.isNotBlank()) appendLine("Bài hát có thể là: $hint")
            appendLine("Các dòng đã nghe:")
            probes.forEach { appendLine(it) }
        }.trim()
        val raw = complete(system, user, apiKey, baseUrl, model, maxTokens = 3_000, webSearch = webSearch) ?: return null
        val json = jsonObject(raw) ?: return null
        if (!json.optBoolean("found", true)) return null
        val title = json.optString("title").trim().takeIf { it.isNotBlank() && it != "null" }.orEmpty()
        val artist = json.optString("artist").trim().takeIf { it.isNotBlank() && it != "null" }.orEmpty()
        val lines = parseLyrics(json.optString("lyrics"))
        if (lines.size < 2) return null
        return CanonicalSong(title, artist, lines)
    }

    private suspend fun complete(
        system: String,
        user: String,
        apiKey: String,
        baseUrl: String,
        model: String,
        maxTokens: Int,
        webSearch: Boolean,
    ): String? = withTimeoutOrNull(if (webSearch) 90_000L else 70_000L) {
        try {
            OpenRouterService.complete(
                systemPrompt = system,
                userPrompt = user,
                apiKey = apiKey,
                baseUrl = baseUrl,
                model = model,
                maxTokens = maxTokens,
                temperature = 0.1,
                webSearch = webSearch,
            ).getOrNull()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    private fun jsonObject(raw: String): JSONObject? {
        val text = raw.trim()
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching { JSONObject(text.substring(start, end + 1)) }.getOrNull()
    }

    // ---------------------------------------------------------------------------------------------------------------
    // aligning the official lines to the recording's own heard clock
    // ---------------------------------------------------------------------------------------------------------------

    /**
     * Maps the official lines onto the recording's own line spans, in the recording's own order and with the official
     * line breaks.
     *
     * A line that was only partly caught is folded into the line it belongs to; a line of the official version that
     * sits between two sung lines and had enough time to be sung is put back with interpolated timing, so a verse the
     * transcriber misheard is not simply dropped; a heard line that matches nothing is kept with its own heard words
     * rather than thrown away, so a remix lyric no source has is not lost. When too little of the section matches,
     * null is returned and the caller keeps the heard words instead.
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
        // strong match, preferring the next official line so the section keeps moving forward
        if (matchedCount >= 2) {
            var cursor = -1
            for (k in 0 until n) {
                val known = match[k]
                if (known >= 0) {
                    cursor = max(cursor, known)
                    continue
                }
                if (normTokens(heard[k].text).size < 3) continue
                var forwardJ = -1
                var forwardScore = ReuseThreshold
                for (c in (cursor + 1) until m) {
                    if (scores[k][c] > forwardScore) {
                        forwardScore = scores[k][c]
                        forwardJ = c
                    }
                }
                if (forwardJ >= 0) {
                    match[k] = forwardJ
                    cursor = forwardJ
                    matchedCount++
                    continue
                }
                // a real repeat of an earlier line (the second chorus) still needs a very strong match
                var repeatJ = -1
                var repeatScore = ReuseThreshold + 0.08f
                for (c in 0..cursor.coerceAtMost(m - 1)) {
                    if (scores[k][c] > repeatScore) {
                        repeatScore = scores[k][c]
                        repeatJ = c
                    }
                }
                if (repeatJ >= 0) {
                    match[k] = repeatJ
                    matchedCount++
                }
            }
        }
        if (matchedCount < min(n, 2)) return null
        if (n >= 5 && matchedCount * 10 < n * 3) return null

        val out = ArrayList<List<HeardWord>>(n)
        var lastCanon = -1
        var lastEndMs = 0L
        var k = 0
        while (k < n) {
            val canonIndex = match[k]
            if (canonIndex < 0) {
                // words from another song, an ad-lib or a line no official copy has: keep them rather than lose them
                if (normTokens(heard[k].text).size >= 3) {
                    out += heard[k].words.map { HeardWord(it.text, it.startMs, it.endMs) }
                    lastEndMs = max(lastEndMs, heard[k].endMs)
                }
                k++
                continue
            }
            // a pause inside one official line answers as several heard lines: they belong to the same row
            val group = ArrayList<HeardLine>()
            while (k < n && match[k] == canonIndex) {
                group += heard[k]
                k++
            }
            val first = group.first()
            val last = group.last()
            if (lastCanon >= 0 && canonIndex > lastCanon + 1) {
                appendSkippedLines(canon, lastCanon + 1, canonIndex, lastEndMs, first.startMs, out)
            }
            val words = ArrayList<HeardWord>()
            for (line in group) words += line.words
            val timed = timeCanonicalLine(canon[canonIndex], words, first.startMs, last.endMs)
            if (timed.isNotEmpty()) {
                out += timed
                lastEndMs = timed.last().endMs
            }
            lastCanon = max(lastCanon, canonIndex)
        }
        return refineTiming(out).takeIf { it.isNotEmpty() }
    }

    /**
     * Puts back the official lines between two sung lines that the recording left time for. A line the transcriber
     * misheard is not lost, while a verse this version simply cuts is not invented because the gap is too short.
     */
    private fun appendSkippedLines(
        canon: List<String>,
        from: Int,
        to: Int,
        fromMs: Long,
        toMs: Long,
        into: MutableList<List<HeardWord>>,
    ) {
        if (from >= to) return
        val gap = toMs - fromMs
        if (gap <= 0) return
        val lines = (from until to).map { canon[it] }.filter { it.isNotBlank() }
        if (lines.isEmpty()) return
        val wordCounts = lines.map { line -> line.split(Regex("\\s+")).count { it.isNotBlank() } }
        // about a fifth of a second per word plus a breath: below that the version cut these lines, not misheard them
        val needed = wordCounts.sumOf { it * 220L + 200L }
        if (gap < needed * 0.55) return
        val total = wordCounts.sum().coerceAtLeast(1)
        var at = fromMs
        for (index in lines.indices) {
            val share = wordCounts[index].toFloat() / total
            val end = (at + (gap * share).toLong()).coerceAtLeast(at + 300L)
            val timed = timeCanonicalLine(lines[index], emptyList(), at, end)
            if (timed.isNotEmpty()) into += timed
            at = end
        }
    }

    private fun coverageInLine(heard: String, canonLine: String): Float {
        val h = normTokens(heard)
        if (h.isEmpty()) return 0f
        val c = normTokens(canonLine).toSet()
        if (c.isEmpty()) return 0f
        return h.count { it in c }.toFloat() / h.size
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
