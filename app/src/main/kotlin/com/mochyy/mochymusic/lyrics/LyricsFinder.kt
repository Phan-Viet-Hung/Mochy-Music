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
    private const val MatchGapOpen = 120
    private const val MaxAlignCells = 8_000_000L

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
    private val VersionNote = Regex("""(?i)\b(remix|mix|version|live|cover|acoustic|instrumental|karaoke|mashup|edit|bootleg|nightcore|sped\s*up|slowed|reverb|extended|radio|prod)\b""")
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
        // a remix/version note in brackets names the version, not the song; the bare title still has to be tried
        val withoutBrackets = BracketGroup.replace(base, " ").trim()
        if (withoutBrackets.isNotBlank() && withoutBrackets != base) {
            add(withoutBrackets)
            for (piece in withoutBrackets.split(TitleSeparator)) add(piece)
        }
        for (match in BracketGroup.findAll(base)) {
            val inner = match.groupValues[1]
            // a version note names the edit (remix, live, cover), not another song title to search for
            if (!VersionNote.containsMatchIn(inner)) add(inner)
        }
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
    fun matchesSongLine(heard: String, song: CanonicalSong, threshold: Float = MixMatchThreshold): Boolean {
        if (normTokens(heard).size < 2) return false
        return song.lines.any { lineScore(heard, it) >= threshold }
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

    /**
     * The official song whose cleaned title matches the library title, provided what was heard really contains at
     * least one of its lines. A title alone can name several recordings or a version with different words; picking
     * the exact-title candidate with the best probe score keeps the title signal without forcing unrelated lyrics
     * onto a recording whose words never match it.
     */
    fun chooseTitleCandidate(candidates: List<CanonicalSong>, title: String, probes: List<String>): CanonicalSong? {
        val exact = candidates.filter { titleMatches(it, title) && it.lines.size >= 2 }
        if (exact.isEmpty()) return null
        val best = exact.maxByOrNull { probeScore(it, probes) } ?: return null
        return best.takeIf { probeMatches(best, probes) >= 1 }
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
        val artistName = artist.trim()
        for (candidate in titleCandidates(title, artist).take(4)) {
            // the artist on a video or upload is often the remix channel, not the original singer: when the artist
            // query only finds a renamed version (or nothing), also look the bare title up so the original is found
            var found = if (artistName.isNotBlank()) {
                lrclibSearch(mapOf("track_name" to candidate, "artist_name" to artistName))
            } else {
                emptyList()
            }
            val exact = found.any { normToken(it.title) == normToken(candidate) }
            if (!exact) {
                val byTitleOnly = lrclibSearch(mapOf("track_name" to candidate))
                if (byTitleOnly.isNotEmpty()) found = found + byTitleOnly
            }
            if (found.isEmpty() && artistName.isNotBlank()) {
                found = lrclibSearch(mapOf("q" to "$candidate $artistName".trim()))
            }
            for (song in found) {
                val key = "${song.title.lowercase(Locale.ROOT)}|${song.artist.lowercase(Locale.ROOT)}|${song.lines.firstOrNull().orEmpty()}"
                val score = rankCandidate(song, candidate, artist, durationSec)
                if (score <= 0f) continue
                val old = scored[key]
                if (old == null || score > old.second) scored[key] = song to score
            }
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

        // 2. no lyrics source has the words: ask the model for the official words even without web search. A model
        // that knows the song can still give the real line breaks, and the answer is checked against the recording
        // just as strictly as a searched one: the words must match most of the heard lines, and alignSection only
        // uses the lines that match, so a made-up verse never replaces what was heard.
        val modelSong = askOfficialLyrics(
            probes = probes,
            titleHint = named?.first ?: titleHint,
            artistHint = named?.second ?: artistHint,
            apiKey = apiKey,
            baseUrl = baseUrl,
            model = model,
            webSearch = webSearch,
        ) ?: return null
        // without a live search a made-up copy is more likely, so it must match three heard lines (or all of them
        // when the stretch is shorter than that) instead of the looser two-line bar used for a searched answer
        val needed = if (webSearch) min(2, probes.size) else min(3, probes.size)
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
        val raw = complete(system, user, apiKey, baseUrl, model, maxTokens = 220, webSearch = webSearch)
        if (raw == null) return null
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
        val raw = complete(system, user, apiKey, baseUrl, model, maxTokens = 3_000, webSearch = webSearch)
        if (raw == null) return null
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
     * Maps the official lines onto the recording's own clock and line breaks.
     *
     * The heard words are aligned to the official words as one ordered stream, not one heard line at a time. That is
     * what a sung line needs: the transcriber often breaks one official line into several short rows, or lets one row
     * run into the next, and its words are frequently misheard. The weighted alignment still finds the official lines
     * through the words it did hear, so a misheard stretch is written with the official words and keeps the official
     * line breaks instead of leaving raw transcription rows between them. A line is used only when enough of its words
     * were actually heard, so a version that cuts a verse does not get that verse invented.
     */
    fun alignSection(song: CanonicalSong, heard: List<HeardLine>): List<List<HeardWord>>? =
        alignSectionDetailed(song, heard)?.lines

    /** Official lines aligned to the recording, plus which heard lines those official lines replaced. */
    class Alignment(val lines: List<List<HeardWord>>, val coveredHeardLines: Set<Int>)

    fun alignSectionDetailed(song: CanonicalSong, heard: List<HeardLine>): Alignment? {
        val canon = song.lines
        if (heard.isEmpty() || canon.isEmpty()) return null

        val canonWords = ArrayList<AlignCanonWord>()
        val lineFrom = IntArray(canon.size)
        val lineTo = IntArray(canon.size)
        for (li in canon.indices) {
            lineFrom[li] = canonWords.size
            val parts = canon[li].split(Regex("\\s+")).filter { it.isNotBlank() }
            for (part in parts) {
                val norm = normToken(part)
                if (norm.isEmpty()) continue
                canonWords += AlignCanonWord(li, part, norm)
            }
            lineTo[li] = canonWords.size
        }
        if (canonWords.isEmpty()) return null

        val heardWords = ArrayList<AlignHeardWord>()
        for (li in heard.indices) {
            for (word in heard[li].words) {
                val norm = normToken(word.text)
                if (norm.isEmpty()) continue
                heardWords += AlignHeardWord(li, word, norm)
            }
        }
        if (heardWords.isEmpty()) return null

        val n = canonWords.size
        val m = heardWords.size
        // the traceback is a byte per state per cell; a pathological hour long song is better left to the heard words
        if (n.toLong() * m > MaxAlignCells) return null

        // words repeat across a song, so similarity is worked out once per distinct pair instead of once per cell
        val canonVocab = ArrayList<String>()
        val canonIds = HashMap<String, Int>()
        val canonTokenId = IntArray(n)
        for (i in 0 until n) {
            val token = canonWords[i].norm
            val id = canonIds[token] ?: canonVocab.size.also {
                canonIds[token] = it
                canonVocab += token
            }
            canonTokenId[i] = id
        }
        val heardVocab = ArrayList<String>()
        val heardIds = HashMap<String, Int>()
        val heardTokenId = IntArray(m)
        for (j in 0 until m) {
            val token = heardWords[j].norm
            val id = heardIds[token] ?: heardVocab.size.also {
                heardIds[token] = it
                heardVocab += token
            }
            heardTokenId[j] = id
        }
        val hSize = heardVocab.size
        val scores = IntArray(canonVocab.size * hSize)
        for (ci in canonVocab.indices) {
            val a = canonVocab[ci]
            val base = ci * hSize
            for (hi in 0 until hSize) {
                val b = heardVocab[hi]
                val similarity = tokenSimilarity(a, b)
                if (similarity > 0f) {
                    scores[base + hi] = (similarity * 1000f).toInt() + minOf(maxOf(a.length, b.length), 10) * 20
                }
            }
        }

        // weighted longest common subsequence of the two word streams. A skipped word costs nothing except when a gap
        // is opened after matching, which keeps the alignment on one contiguous stretch of the song instead of jumping
        // to a repeated chorus far away just because its words are identical.
        val cols = m + 1
        val size = (n + 1) * cols
        val traceMatch = ByteArray(size)
        val traceSkipCanon = ByteArray(size)
        val traceSkipHeard = ByteArray(size)
        val neg = Int.MIN_VALUE / 4
        var prevMatch = IntArray(cols)
        var prevSkipCanon = IntArray(cols)
        var prevSkipHeard = IntArray(cols)
        var curMatch = IntArray(cols)
        var curSkipCanon = IntArray(cols)
        var curSkipHeard = IntArray(cols)
        prevMatch.fill(neg)
        prevSkipCanon.fill(neg)
        prevSkipHeard.fill(neg)
        prevMatch[0] = 0
        for (j in 1..m) {
            // heard words before the first match are a leading skip, not a broken run of the song
            prevSkipHeard[j] = 0
            traceSkipHeard[j] = 1
        }
        for (i in 1..n) {
            curMatch.fill(neg)
            curSkipCanon.fill(neg)
            curSkipHeard.fill(neg)
            val row = i * cols
            // official words before the first match are a leading skip too
            curSkipCanon[0] = 0
            traceSkipCanon[row] = 1
            val scoreBase = canonTokenId[i - 1] * hSize
            for (j in 1..m) {
                // skip this official word: stay in a gap, or open one from a matched pair
                var best = prevSkipCanon[j]
                var choice = 1
                if (prevMatch[j] > neg / 2) {
                    val value = prevMatch[j] - MatchGapOpen
                    if (value > best) {
                        best = value
                        choice = 2
                    }
                }
                if (prevSkipHeard[j] > neg / 2) {
                    val value = prevSkipHeard[j] - MatchGapOpen
                    if (value > best) {
                        best = value
                        choice = 3
                    }
                }
                curSkipCanon[j] = best
                traceSkipCanon[row + j] = choice.toByte()

                // skip this heard word, which is a misheard extra, a repeated syllable or noise
                best = curSkipHeard[j - 1]
                choice = 1
                if (curMatch[j - 1] > neg / 2) {
                    val value = curMatch[j - 1] - MatchGapOpen
                    if (value > best) {
                        best = value
                        choice = 2
                    }
                }
                if (curSkipCanon[j - 1] > neg / 2) {
                    val value = curSkipCanon[j - 1] - MatchGapOpen
                    if (value > best) {
                        best = value
                        choice = 3
                    }
                }
                curSkipHeard[j] = best
                traceSkipHeard[row + j] = choice.toByte()

                // the two words are the same, or close enough to be the same word heard badly
                val score = scores[scoreBase + heardTokenId[j - 1]]
                if (score > 0) {
                    var before = prevMatch[j - 1]
                    choice = 1
                    if (prevSkipCanon[j - 1] > before) {
                        before = prevSkipCanon[j - 1]
                        choice = 2
                    }
                    if (prevSkipHeard[j - 1] > before) {
                        before = prevSkipHeard[j - 1]
                        choice = 3
                    }
                    if (before > neg / 2) {
                        curMatch[j] = before + score
                        traceMatch[row + j] = choice.toByte()
                    }
                }
            }
            val swap = prevMatch
            prevMatch = curMatch
            curMatch = swap
            val swapCanon = prevSkipCanon
            prevSkipCanon = curSkipCanon
            curSkipCanon = swapCanon
            val swapHeard = prevSkipHeard
            prevSkipHeard = curSkipHeard
            curSkipHeard = swapHeard
        }

        val match = IntArray(n) { -1 }
        var state = when {
            prevMatch[m] >= prevSkipCanon[m] && prevMatch[m] >= prevSkipHeard[m] -> 1
            prevSkipCanon[m] >= prevSkipHeard[m] -> 2
            else -> 3
        }
        var i = n
        var j = m
        while (i > 0 || j > 0) {
            val at = i * cols + j
            when (state) {
                1 -> {
                    if (i <= 0 || j <= 0) break
                    match[i - 1] = j - 1
                    val choice = traceMatch[at].toInt()
                    i--
                    j--
                    state = when (choice) {
                        2 -> 2
                        3 -> 3
                        else -> 1
                    }
                }
                2 -> {
                    if (i <= 0) break
                    val choice = traceSkipCanon[at].toInt()
                    i--
                    // in the skip-canon table 1 means staying in this state, 2 came from a match, 3 from skip-heard
                    state = when (choice) {
                        2 -> 1
                        3 -> 3
                        else -> 2
                    }
                }
                else -> {
                    if (j <= 0) break
                    val choice = traceSkipHeard[at].toInt()
                    j--
                    // in the skip-heard table 1 means staying in this state, 2 came from a match, 3 from skip-canon
                    state = when (choice) {
                        2 -> 1
                        3 -> 2
                        else -> 3
                    }
                }
            }
        }

        val matchedPerLine = IntArray(canon.size)
        val matchedHeardLines = BooleanArray(heard.size)
        for (ci in 0 until n) {
            val hj = match[ci]
            if (hj < 0) continue
            matchedPerLine[canonWords[ci].line]++
            matchedHeardLines[heardWords[hj].line] = true
        }
        val matchedHeard = matchedHeardLines.count { it }
        if (matchedHeard < minOf(2, heard.size)) return null

        // a line needs a few real anchors, not one shared word, so a stray common word cannot add a whole line
        val anchored = BooleanArray(canon.size)
        for (li in canon.indices) {
            val total = lineTo[li] - lineFrom[li]
            if (total <= 0) continue
            val needed = if (total <= 2) total else maxOf(2, (total + 3) / 4)
            if (matchedPerLine[li] >= needed) anchored[li] = true
        }
        val first = anchored.indexOfFirst { it }
        val last = anchored.indexOfLast { it }
        if (first < 0 || last < first) return null

        fun firstHeardStart(line: Int): Long? {
            for (ci in lineFrom[line] until lineTo[line]) {
                val hj = match[ci]
                if (hj >= 0) return heardWords[hj].word.startMs
            }
            return null
        }
        fun lastHeardEnd(line: Int): Long? {
            for (ci in lineTo[line] - 1 downTo lineFrom[line]) {
                val hj = match[ci]
                if (hj >= 0) return heardWords[hj].word.endMs
            }
            return null
        }

        // a verse the transcriber missed between two sung lines is put back only when the recording left enough time
        // for it; a version that cut the verse has no gap and is not given words it never sang
        val included = BooleanArray(canon.size)
        var previous = first
        included[previous] = true
        for (li in first + 1..last) {
            if (!anchored[li]) continue
            if (li > previous + 1) {
                val missing = (previous + 1 until li).filter { lineTo[it] > lineFrom[it] }
                val previousEnd = lastHeardEnd(previous)
                val nextStart = firstHeardStart(li)
                if (missing.isNotEmpty() && previousEnd != null && nextStart != null) {
                    val needed = missing.sumOf { (lineTo[it] - lineFrom[it]) * 220L + 200L }
                    val gap = nextStart - previousEnd
                    // a gap filled with other heard words is another verse / song of a remix, not a verse the
                    // transcriber missed; injecting the official lines there would replace what was really sung
                    val heardInGap = heardWords.count { it.word.startMs >= previousEnd && it.word.startMs < nextStart }
                    val gapIsSung = heardInGap >= 2
                    if (gap > 0 && gap >= needed * 55L / 100L && !gapIsSung) {
                        for (index in missing) included[index] = true
                    }
                }
            }
            included[li] = true
            previous = li
        }

        val items = ArrayList<AlignItem>()
        for (li in first..last) {
            if (!included[li]) continue
            for (ci in lineFrom[li] until lineTo[li]) {
                val hj = match[ci]
                items += AlignItem(
                    line = li,
                    text = canonWords[ci].text,
                    heard = if (hj >= 0) heardWords[hj] else null,
                )
            }
        }
        if (items.isEmpty()) return null

        val starts = LongArray(items.size)
        val ends = LongArray(items.size)
        val isAnchor = BooleanArray(items.size)
        for (index in items.indices) {
            val anchor = items[index].heard ?: continue
            val start = anchor.word.startMs.coerceAtLeast(0L)
            starts[index] = start
            ends[index] = maxOf(anchor.word.endMs, start + MinWordMs)
            isAnchor[index] = true
        }
        val anchors = items.indices.filter { isAnchor[it] }
        if (anchors.isEmpty()) return null

        fun fill(fromIndex: Int, toIndex: Int, fromMs: Long, toMs: Long) {
            val count = toIndex - fromIndex
            if (count <= 0) return
            val totalChars = (fromIndex until toIndex).sumOf { items[it].text.length + 1 }.coerceAtLeast(1)
            val span = maxOf(toMs - fromMs, count * MinWordMs)
            var weighted = 0L
            for (index in fromIndex until toIndex) {
                val start = fromMs + span * weighted / totalChars
                weighted += items[index].text.length + 1
                val end = fromMs + span * weighted / totalChars
                starts[index] = start
                ends[index] = maxOf(end, start + MinWordMs)
            }
        }

        val firstAnchor = anchors.first()
        if (firstAnchor > 0) {
            val chars = (0 until firstAnchor).sumOf { items[it].text.length + 1 }
            val span = maxOf(firstAnchor * MinWordMs, chars * 85L)
            fill(0, firstAnchor, (starts[firstAnchor] - span).coerceAtLeast(0L), starts[firstAnchor])
        }
        for (index in 1 until anchors.size) {
            val previousAnchor = anchors[index - 1]
            val nextAnchor = anchors[index]
            if (nextAnchor > previousAnchor + 1) {
                val from = ends[previousAnchor]
                val to = starts[nextAnchor]
                fill(previousAnchor + 1, nextAnchor, from, maxOf(from, to))
            }
        }
        val lastAnchor = anchors.last()
        if (lastAnchor < items.size - 1) {
            val chars = (lastAnchor + 1 until items.size).sumOf { items[it].text.length + 1 }
            val span = maxOf((items.size - lastAnchor - 1) * MinWordMs, chars * 85L)
            fill(lastAnchor + 1, items.size, ends[lastAnchor], ends[lastAnchor] + span)
        }

        val matchedPerHeardLine = IntArray(heard.size)
        for (item in items) {
            val anchor = item.heard ?: continue
            matchedPerHeardLine[anchor.line]++
        }

        val out = ArrayList<List<HeardWord>>()
        val lineSpans = ArrayList<LongRange>()
        val anchorSpans = ArrayList<LongRange?>()
        var currentLine = -1
        var current = ArrayList<HeardWord>()
        var lineStart = Long.MAX_VALUE
        var lineEnd = Long.MIN_VALUE
        var anchorStart = Long.MAX_VALUE
        var anchorEnd = Long.MIN_VALUE
        var hasAnchor = false
        fun flushOut() {
            if (current.isEmpty()) return
            out += current
            lineSpans += lineStart..lineEnd
            anchorSpans += if (hasAnchor) anchorStart..anchorEnd else null
            current = ArrayList()
            lineStart = Long.MAX_VALUE
            lineEnd = Long.MIN_VALUE
            anchorStart = Long.MAX_VALUE
            anchorEnd = Long.MIN_VALUE
            hasAnchor = false
        }
        for (index in items.indices) {
            val item = items[index]
            if (item.line != currentLine) {
                if (current.isNotEmpty()) flushOut()
                currentLine = item.line
            }
            val start = starts[index].coerceAtLeast(0L)
            val end = maxOf(ends[index], start + MinWordMs)
            current += HeardWord(item.text, start, end)
            if (start < lineStart) lineStart = start
            if (end > lineEnd) lineEnd = end
            if (item.heard != null) {
                hasAnchor = true
                if (start < anchorStart) anchorStart = start
                if (end > anchorEnd) anchorEnd = end
            }
        }
        if (current.isNotEmpty()) flushOut()
        if (out.isEmpty()) return null

        // which heard lines the aligned official lines replaced: a heard line whose own words matched the official
        // text is covered, and a misheard line sitting on top of an aligned line's anchor time is its copy; heard
        // lines in a gap between aligned stretches (a rap verse / another song of a remix) overlap neither and are
        // left uncovered so the caller writes them with their own words instead of dropping them
        val covered = HashSet<Int>()
        for (index in heard.indices) {
            val words = heard[index].words
            if (words.isEmpty()) continue
            val matched = matchedPerHeardLine[index]
            if (matched > 0 && matched * 3 >= words.size) {
                covered += index
                continue
            }
            val heardStart = words.first().startMs
            val heardEnd = words.last().endMs
            val duration = (heardEnd - heardStart).coerceAtLeast(1L)
            // official lines that only exist to bridge a missed gap cover the gap by their filled line span, while
            // anchored lines cover their own heard stretch by the words that really matched inside it
            var overlap = 0L
            for (line in out.indices) {
                val span = anchorSpans[line] ?: lineSpans[line]
                val part = minOf(heardEnd, span.last) - maxOf(heardStart, span.first)
                if (part > 0) overlap += part
            }
            if (overlap > 0 && overlap * 2 >= duration) {
                covered += index
            }
        }
        val refined = refineTiming(out)
        if (refined.isEmpty()) return null
        return Alignment(refined, covered)
    }

    private class AlignCanonWord(val line: Int, val text: String, val norm: String)

    private class AlignHeardWord(val line: Int, val word: HeardWord, val norm: String)

    private class AlignItem(val line: Int, val text: String, val heard: AlignHeardWord?)

    /**
     * How close two normalised words are. A short word only matches exactly; a longer one may differ by a consonant or
     * a final sound, which is the usual way a sung word is misheard. The first letter has to survive, which keeps
     * unrelated words of the same length from becoming anchors.
     */
    private fun tokenSimilarity(a: String, b: String): Float {
        if (a == b) return 1f
        val short = minOf(a.length, b.length)
        val long = maxOf(a.length, b.length)
        if (short <= 2) return 0f
        if (a[0] != b[0]) return 0f
        if (long - short > 2) return 0f
        val distance = editDistance(a, b)
        val similarity = 1f - distance.toFloat() / long
        return if (similarity >= 0.66f) similarity else 0f
    }

    private fun editDistance(a: String, b: String): Int {
        if (a == b) return 0
        var previous = IntArray(b.length + 1) { it }
        var current = IntArray(b.length + 1)
        for (i in 1..a.length) {
            current[0] = i
            for (j in 1..b.length) {
                val replace = previous[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1
                current[j] = minOf(previous[j] + 1, current[j - 1] + 1, replace)
            }
            val swap = previous
            previous = current
            current = swap
        }
        return previous[b.length]
    }

    /** Keeps every word and line moving forward in time, with no word shorter than the sweep needs. */
    fun normalizeTiming(lines: List<List<HeardWord>>): List<List<HeardWord>> {
        var previousStart = Long.MIN_VALUE / 4
        var previousEnd = Long.MIN_VALUE / 4
        val out = ArrayList<List<HeardWord>>(lines.size)
        for (line in lines) {
            val kept = ArrayList<HeardWord>(line.size)
            for (word in line) {
                val start = max(word.startMs.coerceAtLeast(0L), previousStart + 30L)
                val end = maxOf(word.endMs, start + MinWordMs, previousEnd)
                kept += HeardWord(word.text, start, end)
                previousStart = start
                previousEnd = end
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
