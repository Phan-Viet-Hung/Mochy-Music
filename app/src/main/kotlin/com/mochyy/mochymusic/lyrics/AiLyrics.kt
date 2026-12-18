// the lyricist: when a song has no lyrics, or its lyrics do not fit what is being sung, it listens to the recording
// itself first and writes the words with their own times so each one lights up as it is heard; the video's captions
// are the fallback when no listening model is set up or there is no voice to hear

package com.mochyy.mochymusic.lyrics

import android.content.Context
import android.util.LruCache
import androidx.datastore.preferences.core.Preferences
import com.mochyy.mochymusic.api.OpenRouterService
import com.mochyy.mochymusic.api.SpeechToText
import com.mochyy.mochymusic.api.TranslationProviders
import com.mochyy.mochymusic.backend.CatalogBackend
import com.mochyy.mochymusic.constants.AiLyricsKey
import com.mochyy.mochymusic.constants.AiProviderKey
import com.mochyy.mochymusic.constants.AiSttModelKey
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import java.io.File
import java.text.Normalizer
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
object AiLyrics {
    /** The provider name saved beside a generated row, so the source picker can show where it came from. */
    const val ProviderName = "Mochy AI"

    private class TimedLine(val startMs: Long, var endMs: Long, var text: String)

    // a song that had nothing to listen to is left alone for a while instead of asking the captions again on every play
    private val misses = LruCache<String, Long>(96)

    // 0..1 while the recording is being read, null when nothing is being listened to; the lyrics page shows it
    private val _listenProgress = MutableStateFlow<Float?>(null)
    val listenProgress: StateFlow<Float?> = _listenProgress.asStateFlow()

    /** What the listener has heard, found and written so far; tapping the listening chip shows it. */
    data class ListenStatus(
        val songId: String,
        val progress: Float,
        val phase: Phase,
        val songTitle: String? = null,
        val songArtist: String? = null,
        val searchTitle: String? = null,
        val searchArtist: String? = null,
        val foundTitle: String? = null,
        val foundArtist: String? = null,
        val foundSource: Source? = null,
        val foundLines: Int = 0,
        val heardSlices: Int = 0,
        val totalSlices: Int = 0,
        val heardWords: Int = 0,
        val heardLines: Int = 0,
        val processedLines: Int = 0,
        val writtenLines: Int = 0,
        val totalLines: Int = 0,
        val events: List<Event> = emptyList(),
    ) {
        enum class Phase { Audio, Transcribing, Identifying, Writing, Repairing, Captions, Done }
        enum class Source { Saved, Library, Lrclib, Ai }
        data class Event(
            val kind: Kind,
            val title: String? = null,
            val artist: String? = null,
            val source: Source? = null,
            val count: Int = 0,
            val total: Int = 0,
        ) {
            enum class Kind { Audio, Lines, LookupTitle, LookupPhrase, Found, NotFound, Align, Captions, Done }
        }
    }

    private val _listenStatus = MutableStateFlow<ListenStatus?>(null)
    val listenStatus: StateFlow<ListenStatus?> = _listenStatus.asStateFlow()

    private class Reporter(songId: String, title: String?, artist: String?) {
        var current = ListenStatus(
            songId = songId,
            progress = 0f,
            phase = ListenStatus.Phase.Audio,
            songTitle = title,
            songArtist = artist,
        )
            private set

        fun update(transform: (ListenStatus) -> ListenStatus) {
            val next = transform(current)
            current = next
            AiLyrics._listenStatus.value = next
            AiLyrics._listenProgress.value = next.progress.coerceIn(0f, 1f)
        }

        fun event(event: ListenStatus.Event) {
            update { current ->
                current.copy(events = (current.events + event).takeLast(32))
            }
        }

        fun found(song: CanonicalSong, source: ListenStatus.Source) {
            val event = ListenStatus.Event(
                kind = ListenStatus.Event.Kind.Found,
                title = song.title,
                artist = song.artist,
                source = source,
                count = song.lines.size,
            )
            update { current ->
                current.copy(
                    foundTitle = song.title.ifBlank { current.foundTitle },
                    foundArtist = song.artist.ifBlank { current.foundArtist },
                    foundSource = source,
                    foundLines = song.lines.size,
                    events = (current.events + event).takeLast(32),
                )
            }
        }
    }

    private fun clearLive() {
        _listenProgress.value = null
        _listenStatus.value = null
    }

    /** Ends the live progress of a run; the last failure (if any) stays for the page to show. */
    fun clearLiveProgress() {
        clearLive()
    }

    /** Why the last listen did not produce lyrics, so the page can say it instead of staying silent. */
    data class Failure(val songId: String, val reason: Reason, val detail: String? = null) {
        enum class Reason { NoKey, UnsupportedProvider, NoAudio, NothingHeard, ProviderError, Offline }
    }

    private val _failure = MutableStateFlow<Failure?>(null)
    val failure: StateFlow<Failure?> = _failure.asStateFlow()

    fun clearFailure() {
        _failure.value = null
    }

    /** The listener was stopped by hand: nothing is running any more, so progress and old errors are cleared. */
    fun clearProgress() {
        clearLive()
        _failure.value = null
    }

    private fun fail(songId: String, reason: Failure.Reason, detail: String? = null) {
        _failure.value = Failure(songId, reason, detail)
    }

    /**
     * Writes lyrics for [mediaMetadata] the way they are really sung.
     *
     * It listens to the recording itself: a speech-to-text model hears the sung words with their own start and end
     * times, the lyrics a provider already found supply the official words wherever they match line by line, and the
     * chat model repairs the remaining misheard lines (remixes and mashups included), all timed by what was heard.
     * When no listening model is set up, or nothing singable came through, the video's own captions are used instead.
     *
     * [existingLyrics] is the best lyrics a provider already found. They are kept unless they are missing, untimed,
     * or clearly disagree with what was heard. [force] skips that judgement and the short miss cache, for the listener
     * asking by hand.
     */
    suspend fun generate(
        context: Context,
        mediaMetadata: MediaMetadata,
        existingLyrics: String? = null,
        force: Boolean = false,
    ): LyricsWithProvider? = withContext(Dispatchers.IO) {
        val preferences = context.dataStore.data.first()
        val enabled = preferences[AiLyricsKey] != false
        if (!force && !enabled) return@withContext null
        if (OfflineMode.isOn) {
            fail(mediaMetadata.id, Failure.Reason.Offline)
            return@withContext null
        }

        val existing = existingLyrics
            ?.takeIf { it.isNotBlank() && it != LyricsEntity.LYRICS_NOT_FOUND && it != LyricsHelper.NoConnectionProvider }
        if (existing != null && !force && !needsRepair(existing)) return@withContext null

        // the key and model are part of the miss key, so pasting a key in the settings is picked up on the next play
        // instead of waiting out the ten minute miss cache from the run that had no key
        val setup = listOf(
            preferences[AiProviderKey] ?: "OpenRouter",
            preferences[AiSttModelKey].orEmpty(),
            preferences[OpenRouterApiKey].orEmpty().hashCode().toString(),
        ).joinToString("|")
        val key = "${mediaMetadata.id}|${existing?.hashCode() ?: 0}|$setup"
        if (!force) {
            val missedAt = misses.get(key)
            if (missedAt != null && System.currentTimeMillis() - missedAt < MissRetryMs) return@withContext null
        }

        // 1. the song itself
        when (val heard = listen(context, preferences, mediaMetadata, existing, force)) {
            is Listening.Wrote -> {
                misses.remove(key)
                return@withContext heard.lyrics
            }
            // what is saved already says the same words, so nothing is replaced
            Listening.Agreed -> return@withContext null
            Listening.Unavailable -> Unit
        }

        // 2. no model heard the song: the video's own captions
        clearLive()
        val fallback = Reporter(
            songId = mediaMetadata.id,
            title = mediaMetadata.title.trim().takeIf { it.isNotBlank() },
            artist = mediaMetadata.artists.joinToString { it.name }.trim().takeIf { it.isNotBlank() },
        )
        fallback.update { it.copy(progress = 0.05f, phase = ListenStatus.Phase.Captions) }
        val captions = captionsFor(mediaMetadata)
        val track = captions?.let(::chooseTrack)
        val cues = if (captions != null && track != null) VideoCaptionSource.cues(captions, track) else null
        var lines = cues?.let(::linesFromCues).orEmpty().filter { it.text.isNotBlank() }
        if (lines.size < MinLines) {
            misses.put(key, System.currentTimeMillis())
            return@withContext null
        }
        fallback.update { it.copy(progress = 0.5f, phase = ListenStatus.Phase.Captions) }
        fallback.event(ListenStatus.Event(ListenStatus.Event.Kind.Captions, count = lines.size))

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
        fallback.update { it.copy(progress = 0.85f, phase = ListenStatus.Phase.Captions) }
        if (cleaned != null && cleaned.size == lines.size) {
            lines = lines.mapIndexed { index, line ->
                val tidy = cleanLineText(cleaned[index])
                line.also { it.text = tidy.ifBlank { cleanLineText(line.text) } }
            }
        }

        val lrc = toLrc(lines)
        if (lrc.isBlank()) {
            misses.put(key, System.currentTimeMillis())
            return@withContext null
        }
        misses.remove(key)
        fallback.update { current ->
            val doneEvent = ListenStatus.Event(ListenStatus.Event.Kind.Done, count = lines.size)
            current.copy(
                progress = 1f,
                phase = ListenStatus.Phase.Done,
                writtenLines = lines.size,
                events = (current.events + doneEvent).takeLast(32),
            )
        }
        LyricsWithProvider(lrc, ProviderName)
    }

    private suspend fun captionsFor(mediaMetadata: MediaMetadata): VideoCaptionsInfo? {
        if (!CatalogBackend.isAvailable.value) return null
        val videoId = if (mediaMetadata.isVideoSong) {
            mediaMetadata.id
        } else {
            withTimeoutOrNull(15_000L) {
                try {
                    findOfficialMusicVideoId(
                        mediaMetadata.title,
                        mediaMetadata.artists.joinToString { it.name },
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
            }
        } ?: return null
        return withTimeoutOrNull(15_000L) {
            try {
                VideoCaptionSource.captions(videoId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
        }
    }

    // auto captions follow the sung words; uploaded tracks are often a translation and only used when there is nothing else
    private fun chooseTrack(captions: VideoCaptionsInfo): CaptionTrackInfo? {
        val tracks = captions.tracks
        if (tracks.isEmpty()) return null
        return tracks.firstOrNull { it.isAutoGenerated } ?: tracks.first()
    }

    private fun needsRepair(existing: String): Boolean {
        val lines = LyricsUtils.parseLyrics(existing)
        if (lines.size < MinLines) return true
        if (LyricsUtils.isUnsynced(lines)) return true
        val sung = lines.filter { !it.isBackground && it.text.isNotBlank() }
        if (sung.isEmpty()) return true
        // word timed lines already light up word by word; when at least 95% of them carry their own times the copy is
        // treated as accurate enough and the recording is not listened to again, which is the "at most 5% wrong" rule
        val timed = sung.count { !it.words.isNullOrEmpty() }
        if (timed.toFloat() / sung.size >= GoodEnoughRatio) return false
        // line timed lyrics still need the recording: only listening can give each word its own time
        return true
    }

    /**
     * Reads the recording with a speech-to-text model and writes an enhanced lrc: every line stamped, and every word
     * stamped inside it so the renderer sweeps it as it is sung. Null whenever the recording could not be heard or the
     * words in hand already fit, leaving the caller to try the captions.
     */
    private sealed interface Listening {
        object Unavailable : Listening
        object Agreed : Listening
        class Wrote(val lyrics: LyricsWithProvider) : Listening
    }

    private class SongSegment(val fromLine: Int, val song: CanonicalSong?)

    private suspend fun listen(
        context: Context,
        preferences: Preferences,
        mediaMetadata: MediaMetadata,
        existing: String?,
        force: Boolean,
    ): Listening {
        if (!AiLyricsAudio.isReady()) {
            fail(mediaMetadata.id, Failure.Reason.NoAudio)
            return Listening.Unavailable
        }
        val providerId = preferences[AiProviderKey] ?: "OpenRouter"
        val provider = TranslationProviders.of(providerId)
        // the key alone does not name a model: the provider picked for translation decides where the key is sent
        if (!provider.isAi || !SpeechToText.canListen(providerId)) {
            fail(mediaMetadata.id, Failure.Reason.UnsupportedProvider, provider.label)
            return Listening.Unavailable
        }
        val apiKey = preferences[OpenRouterApiKey].orEmpty()
        if (!TranslationProviders.hasKeyFor(providerId, apiKey, preferences[DeeplApiKey].orEmpty())) {
            fail(mediaMetadata.id, Failure.Reason.NoKey, provider.label)
            return Listening.Unavailable
        }
        val endpoint = SpeechToText.endpoint(
            TranslationProviders.chatUrl(providerId, preferences[OpenRouterBaseUrlKey].orEmpty()),
        )
        val model = SpeechToText.modelFor(providerId, preferences[AiSttModelKey].orEmpty())
        // no text is sent as whisper's prompt: that field is a transcript continuation, not an instruction, and an
        // English sentence in it made the model answer Vietnamese singing in English or in the language of the
        // library title. The audio alone is asked, and the language is corrected from what came back.
        val metaText = listOf(
            mediaMetadata.title,
            mediaMetadata.artists.joinToString { it.name },
            mediaMetadata.album?.title.orEmpty(),
        ).filter { it.isNotBlank() }.joinToString(" ")
        val metadataLanguage = LyricsFinder.languageHint(
            mediaMetadata.title,
            mediaMetadata.artists.joinToString { it.name },
            mediaMetadata.album?.title.orEmpty(),
        )
        // only a Vietnamese name is treated as a language sign: "Nơi Này Có Anh" says Vietnamese, while a Chinese or
        // Russian video title over a Vietnamese cover must not decide the language of the singing
        val vietnameseSong = metadataLanguage == "vi"
        val metadataLatin = metaText.any { it.isLetter() } && LyricsFinder.scriptFamily(metaText) == "latin"
        val expectedScript = if (vietnameseSong) "latin" else null

        val reporter = Reporter(
            songId = mediaMetadata.id,
            title = mediaMetadata.title.trim().takeIf { it.isNotBlank() },
            artist = mediaMetadata.artists.joinToString { it.name }.trim().takeIf { it.isNotBlank() },
        )
        reporter.update { it.copy(progress = 0f, phase = ListenStatus.Phase.Audio) }
        // one folder per run, so a stopped run can clean up without touching a newer run for the same song
        val dir = File(File(context.cacheDir, "ai-lyrics"), "${mediaMetadata.id.hashCode()}-${System.nanoTime()}")
        var audioError: String? = null
        val chunks: List<AiLyricsAudio.Chunk> = try {
            AiLyricsAudio.chunks(mediaMetadata, dir) { heard ->
                reporter.update { current ->
                    current.copy(progress = heard.coerceIn(0f, 1f) * 0.35f, phase = ListenStatus.Phase.Audio)
                }
            }
        } catch (e: CancellationException) {
            runCatching { dir.deleteRecursively() }
            throw e
        } catch (e: Exception) {
            audioError = e.message ?: e.javaClass.simpleName
            emptyList()
        }
        if (chunks.isEmpty()) {
            runCatching { dir.deleteRecursively() }
            clearLive()
            fail(mediaMetadata.id, Failure.Reason.NoAudio, audioError ?: "no audio samples decoded")
            return Listening.Unavailable
        }

        reporter.update {
            it.copy(
                progress = 0.35f,
                phase = ListenStatus.Phase.Transcribing,
                totalSlices = chunks.size,
            )
        }
        reporter.event(ListenStatus.Event(ListenStatus.Event.Kind.Audio, count = chunks.size))

        val heard = ArrayList<HeardWord>()
        var failed = 0
        var heardSlices = 0
        var totalSegments = 0
        var keptSegments = 0
        var lastError: String? = null
        try {
            for ((index, chunk) in chunks.withIndex()) {
                currentCoroutineContext().ensureActive()
                reporter.update {
                    it.copy(
                        progress = 0.35f + 0.5f * index / chunks.size,
                        phase = ListenStatus.Phase.Transcribing,
                        heardSlices = heardSlices,
                        totalSlices = chunks.size,
                        heardWords = heard.size,
                    )
                }
                val bytes = runCatching { chunk.file.readBytes() }.getOrNull()
                if (bytes == null) lastError = "không đọc được tệp đoạn nhạc"
                var outcome = if (bytes == null) null else SpeechToText.transcribeOutcome(
                    audio = bytes,
                    format = "wav",
                    endpoint = endpoint,
                    apiKey = apiKey,
                    model = model,
                )
                var result = outcome?.result
                // a slice answered in a script this song cannot be in (or in another language while the song's own
                // name is clearly Vietnamese) is heard again in Vietnamese; the better answer is kept
                if (bytes != null && result != null &&
                    needsSecondHearing(result, vietnameseSong, metadataLatin, expectedScript)
                ) {
                    val retry = SpeechToText.transcribeOutcome(
                        audio = bytes,
                        format = "wav",
                        endpoint = endpoint,
                        apiKey = apiKey,
                        model = model,
                        language = "vi",
                    )
                    val retryResult = retry?.result
                    if (retryResult != null && answerText(retryResult).isNotBlank()) {
                        val picked = pickHearing(result, retryResult, vietnameseSong)
                        result = picked
                        outcome = if (picked === retryResult) retry else outcome
                    }
                }
                // the model was unsure and still answered in a script this song never uses: writing it would put
                // Chinese or Russian words into a Vietnamese line, so the slice is dropped instead
                val unusable = result != null && isForeignScript(result, expectedScript)
                val answeredSegments = result?.segmentsTotal ?: 0
                if (unusable) result = null
                if (result == null) {
                    totalSegments += answeredSegments
                    if (!unusable) {
                        outcome?.error?.let { lastError = it }
                        // a provider that cannot hear at all would fail every slice, so a few in a row end the
                        // listening and the captions take over; one failure on its own is a retry with the next slice
                        if (++failed >= 4 || isFatalError(lastError)) break
                        delay(600L * failed)
                    }
                    continue
                }
                failed = 0
                heardSlices += 1
                totalSegments += result.segmentsTotal
                keptSegments += result.segments.size
                chunk.file.delete()
                val span = (chunk.endMs - chunk.startMs).coerceAtLeast(1L)
                // word times are the good answer; sentence times, a plain transcript, or words with no times at all
                // are spread over the stretch the model heard
                val raw = when {
                    result.words.isEmpty() -> spreadWords(result.segments)
                    result.words.all { it.endMs <= it.startMs } ->
                        spreadWords(listOf(SpeechToText.Word(result.words.joinToString(" ") { it.text }, 0L, span)))
                    else -> result.words
                }
                // a model answering in milliseconds instead of seconds would push every word past the slice
                val millis = raw.any { it.startMs > span + 2_000L || it.endMs > span + 2_000L }
                val pieces = if (millis) raw.map { SpeechToText.Word(it.text, it.startMs / 1_000L, it.endMs / 1_000L) } else raw
                // the head of every slice after the first was already heard at the end of the one before it
                val skipBefore = if (index == 0) Long.MIN_VALUE else chunk.startMs + BoundarySkipMs
                for (piece in pieces) {
                    val start = chunk.startMs + piece.startMs.coerceIn(0L, span)
                    if (start < skipBefore) continue
                    val text = cleanWord(piece.text) ?: continue
                    val end = (chunk.startMs + piece.endMs.coerceIn(0L, span)).coerceAtLeast(start + MinWordMs)
                    heard += HeardWord(text, start, end)
                }
                reporter.update {
                    it.copy(
                        heardSlices = heardSlices,
                        totalSlices = chunks.size,
                        heardWords = heard.size,
                    )
                }
            }
        } finally {
            runCatching { dir.deleteRecursively() }
        }

        if (heard.size < MinHeardWords) {
            val detail = buildString {
                append("nghe $heardSlices/${chunks.size} đoạn")
                if (totalSegments > 0) append(", giữ $keptSegments/$totalSegments câu")
                append(", ${heard.size} từ")
                lastError?.takeIf { it.isNotBlank() }?.let { append("; $it") }
            }
            if (heardSlices == 0 && lastError != null) {
                fail(mediaMetadata.id, Failure.Reason.ProviderError, lastError)
            } else {
                fail(mediaMetadata.id, Failure.Reason.NothingHeard, detail)
            }
            clearLive()
            return Listening.Unavailable
        }
        heard.sortBy { it.startMs }
        // never let two words start at once, the boundary overlap can otherwise leave them on the same instant
        var previousStart = 0L
        for (word in heard) {
            if (word.startMs < previousStart) word.startMs = previousStart
            previousStart = word.startMs + 30L
        }
        val ordered = heard

        // lyrics already word timed and saying the same words as the song are left alone; a plain line timed copy is
        // replaced even when its words match, because the point of listening is to get the per-word times it lacks
        if (existing != null && !force) {
            val existingLines = LyricsUtils.parseLyrics(existing)
            val sungLines = existingLines.filter { !it.isBackground && it.text.isNotBlank() }
            val fullyTimed = sungLines.isNotEmpty() &&
                sungLines.count { !it.words.isNullOrEmpty() }.toFloat() / sungLines.size >= GoodEnoughRatio
            if (existingLines.size >= MinLines && !LyricsUtils.isUnsynced(existingLines) &&
                fullyTimed && agrees(existingLines, ordered)
            ) {
                _failure.value = null
                return Listening.Agreed
            }
        }

        // fold the heard words into sung lines exactly as the transcriber paused them, then look the original song up:
        // title first (including the copy Mochy already saved), then the heard lyric phrase, then the AI web lookup;
        // a later stretch that stops matching the first song is treated as another song of a remix / mashup
        val heardLines = groupLines(ordered).map { words ->
            HeardLine(words.map { word ->
                HeardWord(cleanLineText(word.text), word.startMs, word.endMs)
            }.filter { it.text.isNotBlank() })
        }.filter { it.words.isNotEmpty() }
        if (heardLines.isEmpty()) {
            fail(mediaMetadata.id, Failure.Reason.NothingHeard, "nghe $heardSlices/${chunks.size} đoạn nhưng không gom được dòng")
            clearLive()
            return Listening.Unavailable
        }

        reporter.update {
            it.copy(
                progress = 0.86f,
                phase = ListenStatus.Phase.Identifying,
                heardLines = heardLines.size,
                heardWords = ordered.size,
            )
        }
        reporter.event(ListenStatus.Event(ListenStatus.Event.Kind.Lines, count = heardLines.size))
        val segments = identifySegments(preferences, mediaMetadata, existing, heardLines, reporter)
        val finalLines = assembleLyrics(context, preferences, mediaMetadata, heardLines, segments, reporter)
        if (finalLines.isEmpty()) {
            fail(mediaMetadata.id, Failure.Reason.NothingHeard, "${heardLines.size} dòng nghe được nhưng không viết được lời")
            clearLive()
            return Listening.Unavailable
        }
        val lrc = finalLines.mapNotNull { words -> if (words.isEmpty()) null else richLine(words) }.joinToString("\n")
        if (lrc.isBlank()) {
            fail(mediaMetadata.id, Failure.Reason.NothingHeard, "không tạo được dòng lời có mốc thời gian")
            clearLive()
            return Listening.Unavailable
        }
        reporter.update { current ->
            val doneEvent = ListenStatus.Event(ListenStatus.Event.Kind.Done, count = finalLines.size)
            current.copy(
                progress = 1f,
                phase = ListenStatus.Phase.Done,
                processedLines = heardLines.size,
                totalLines = heardLines.size,
                writtenLines = finalLines.size,
                events = (current.events + doneEvent).takeLast(32),
            )
        }
        _failure.value = null
        return Listening.Wrote(LyricsWithProvider(lrc, ProviderName))
    }

    // Splits the heard lines into stretches of original songs. The first 3-5 heard lines decide the main song by
    // title first; whenever 2 or more following lines stop matching it, the next lines are looked up as a new original
    // song (a remix or mashup), and the same is repeated to the end.
    private suspend fun identifySegments(
        preferences: Preferences,
        mediaMetadata: MediaMetadata,
        existingLyrics: String?,
        lines: List<HeardLine>,
        reporter: Reporter,
    ): List<SongSegment> {
        if (lines.isEmpty()) return emptyList()
        reporter.update {
            it.copy(
                progress = maxOf(it.progress, 0.88f),
                phase = ListenStatus.Phase.Identifying,
            )
        }
        val firstProbes = lines.take(ProbeLines).map { it.text }
        var firstSong = findCanonical(preferences, mediaMetadata, firstProbes, tryTitle = true, existingLyrics = existingLyrics, reporter = reporter)
        if (firstSong == null && lines.size > ProbeLines) {
            val moreProbes = lines.take(minOf(ProbeLines * 2, lines.size)).map { it.text }
            firstSong = findCanonical(preferences, mediaMetadata, moreProbes, tryTitle = true, existingLyrics = existingLyrics, reporter = reporter)
        }

        val segments = ArrayList<SongSegment>()
        val identifiedFromLines = HashSet<Int>()
        var current: CanonicalSong? = firstSong
        var scan = 0
        var lookups = if (firstSong != null) 1 else 2

        if (current == null) {
            // the title found nothing: sample a few stretches from the start, so a mashup whose first lines are an
            // intro or noise still gets the song it really opens with
            while (scan + MixSwitchLines <= lines.size && lookups < MaxSegmentLookups) {
                val probes = lines.subList(scan, minOf(scan + ProbeLines, lines.size)).map { it.text }
                val song = findCanonical(preferences, mediaMetadata, probes, tryTitle = false, existingLyrics = null, reporter = reporter)
                lookups++
                identifiedFromLines += scan
                if (song != null) {
                    if (scan > 0) segments += SongSegment(0, null)
                    segments += SongSegment(scan, song)
                    current = song
                    break
                }
                if (segments.lastOrNull()?.song != null || segments.isEmpty()) segments += SongSegment(scan, null)
                scan += ProbeLines
            }
            if (current == null) return listOf(SongSegment(0, null))
        } else {
            segments += SongSegment(0, current)
        }

        while (scan < lines.size) {
            val song = current
            if (song != null && LyricsFinder.matchesSongLine(lines[scan].text, song)) {
                scan++
                continue
            }
            val runEnd = if (song == null) {
                minOf(lines.size, scan + ProbeLines)
            } else {
                var end = scan
                while (end < lines.size && !LyricsFinder.matchesSongLine(lines[end].text, song)) end++
                end
            }
            if (runEnd - scan < MixSwitchLines) {
                scan = runEnd
                continue
            }
            if (scan in identifiedFromLines || lookups >= MaxSegmentLookups) {
                scan = runEnd
                continue
            }
            val probes = lines.subList(scan, minOf(runEnd, scan + ProbeLines)).map { it.text }
            val nextSong = findCanonical(preferences, mediaMetadata, probes, tryTitle = false, existingLyrics = null, reporter = reporter)
            lookups++
            identifiedFromLines += scan
            val previous = current
            if (nextSong != null && (previous == null || !sameSong(nextSong, previous))) {
                val known = segments.indexOfLast { it.fromLine == scan }
                if (known >= 0) segments[known] = SongSegment(scan, nextSong) else segments += SongSegment(scan, nextSong)
                current = nextSong
                continue
            }
            // no original found for these lines: keep them as heard words instead of forcing the previous song's
            // words on them, then keep scanning for a later stretch that can be identified
            if (segments.none { it.fromLine == scan } && (segments.lastOrNull()?.song != null || segments.isEmpty())) {
                segments += SongSegment(scan, null)
            }
            scan = runEnd
        }
        return segments.sortedBy { it.fromLine }.distinctBy { it.fromLine }
    }

    private fun sameSong(a: CanonicalSong, b: CanonicalSong): Boolean =
        a.lines == b.lines || (
            a.title.isNotBlank() && a.artist.isNotBlank() &&
                a.title.equals(b.title, ignoreCase = true) && a.artist.equals(b.artist, ignoreCase = true)
            )

    private suspend fun findCanonical(
        preferences: Preferences,
        mediaMetadata: MediaMetadata,
        probes: List<String>,
        tryTitle: Boolean,
        existingLyrics: String?,
        reporter: Reporter,
    ): CanonicalSong? {
        val usable = probes.map { cleanLineText(it) }.filter { it.isNotBlank() }.take(ProbeLines)
            .ifEmpty { probes.map { it.trim() }.filter { it.isNotBlank() }.take(ProbeLines) }
        if (usable.isEmpty()) return null
        val title = mediaMetadata.title
        val artist = mediaMetadata.artists.joinToString { it.name }

        // 1. by the song's own name in the library, including lyrics Mochy already found for that title, then LRCLIB.
        // A cleaned title that matches a found song exactly is trusted even when the transcriber misheard many lines:
        // the title is a stronger signal than the speech, and dropping a correct original was how misheard words won.
        if (tryTitle) {
            reporter.update {
                it.copy(
                    phase = ListenStatus.Phase.Identifying,
                    searchTitle = title.trim().takeIf { value -> value.isNotBlank() },
                    searchArtist = artist.trim().takeIf { value -> value.isNotBlank() },
                )
            }
            val fromLibrary = LyricsFinder.fromProviderLyrics(existingLyrics, title, artist)
            // fromProviderLyrics carries the requested title, so a title check against it would always pass; only
            // the words themselves can tell whether the saved lyrics are the song that is actually playing
            if (fromLibrary != null && LyricsFinder.probeScore(fromLibrary, usable) >= CanonicalProbeMatch) {
                reporter.found(fromLibrary, ListenStatus.Source.Saved)
                return fromLibrary
            }
            reporter.event(ListenStatus.Event(ListenStatus.Event.Kind.LookupTitle, title = title, artist = artist))
            val byTitle = LyricsFinder.searchByTitle(title, artist, mediaMetadata.duration)
            byTitle.firstOrNull { LyricsFinder.titleMatches(it, title) && it.lines.size >= 2 }?.let { song ->
                reporter.found(song, ListenStatus.Source.Lrclib)
                return song
            }
            bestCanonical(byTitle, usable)?.let { song ->
                reporter.found(song, ListenStatus.Source.Lrclib)
                return song
            }
        }

        // 2. the chat model names the original song from the heard lines, then its official words are looked up by
        // that name and checked against the recording; the model's own copy is only used when no source has the song
        val providerId = preferences[AiProviderKey] ?: "OpenRouter"
        val provider = TranslationProviders.of(providerId)
        if (provider.isAi) {
            val apiKey = preferences[OpenRouterApiKey].orEmpty()
            if (TranslationProviders.hasKeyFor(providerId, apiKey, preferences[DeeplApiKey].orEmpty())) {
                reporter.update {
                    it.copy(
                        phase = ListenStatus.Phase.Identifying,
                        searchTitle = null,
                        searchArtist = null,
                    )
                }
                reporter.event(ListenStatus.Event(ListenStatus.Event.Kind.LookupPhrase))
                val baseUrl = TranslationProviders.chatUrl(providerId, preferences[OpenRouterBaseUrlKey].orEmpty())
                val model = preferences[OpenRouterModelKey].orEmpty().ifBlank { provider.defaultModel }
                val identified = LyricsFinder.identifyByPhrase(
                    heardLines = usable,
                    titleHint = if (tryTitle) title else "",
                    artistHint = if (tryTitle) artist else "",
                    apiKey = apiKey,
                    baseUrl = baseUrl,
                    model = model,
                    webSearch = providerId == "OpenRouter",
                    durationSec = mediaMetadata.duration,
                )
                // identifyByPhrase only returns a song whose words were checked against the heard lines
                if (identified != null) {
                    reporter.found(identified, ListenStatus.Source.Ai)
                    return identified
                }
            }
        }
        reporter.event(
            ListenStatus.Event(
                kind = ListenStatus.Event.Kind.NotFound,
                title = if (tryTitle) title.trim().takeIf { it.isNotBlank() } else null,
            ),
        )
        return null
    }

    private fun bestCanonical(candidates: List<CanonicalSong>, probes: List<String>): CanonicalSong? {
        var best: CanonicalSong? = null
        var bestScore = 0f
        for (candidate in candidates) {
            if (candidate.lines.size < 2) continue
            val score = LyricsFinder.probeScore(candidate, probes)
            if (score > bestScore) {
                bestScore = score
                best = candidate
            }
        }
        return best?.takeIf { bestScore >= CanonicalProbeMatch }
    }

    // Aligns each stretch to its original song's own line breaks and timing, or cleans the heard words when no
    // original was found; the final timing comparison repeats until the word layout stops changing.
    private suspend fun assembleLyrics(
        context: Context,
        preferences: Preferences,
        mediaMetadata: MediaMetadata,
        heardLines: List<HeardLine>,
        segments: List<SongSegment>,
        reporter: Reporter,
    ): List<List<HeardWord>> {
        val out = ArrayList<List<HeardWord>>()
        val total = heardLines.size
        reporter.update {
            it.copy(
                progress = maxOf(it.progress, 0.9f),
                phase = ListenStatus.Phase.Writing,
                processedLines = 0,
                totalLines = total,
                writtenLines = 0,
            )
        }
        fun reportProgress(processed: Int, phase: ListenStatus.Phase) {
            val clamped = processed.coerceIn(0, total)
            val fraction = if (total == 0) 1f else clamped.toFloat() / total
            reporter.update { current ->
                current.copy(
                    progress = 0.9f + 0.09f * fraction,
                    phase = phase,
                    processedLines = clamped,
                    totalLines = total,
                    writtenLines = out.size,
                )
            }
        }
        val ordered = segments.ifEmpty { listOf(SongSegment(0, null)) }
        for ((index, segment) in ordered.withIndex()) {
            val start = segment.fromLine.coerceIn(0, heardLines.size)
            val end = (ordered.getOrNull(index + 1)?.fromLine ?: heardLines.size).coerceIn(start, heardLines.size)
            if (start >= end) continue
            val slice = heardLines.subList(start, end)
            val song = segment.song
            if (song != null) {
                reporter.update {
                    it.copy(
                        phase = ListenStatus.Phase.Writing,
                        searchTitle = song.title.trim().takeIf { value -> value.isNotBlank() } ?: it.searchTitle,
                        searchArtist = song.artist.trim().takeIf { value -> value.isNotBlank() } ?: it.searchArtist,
                    )
                }
                val aligned = LyricsFinder.alignSection(song, slice)
                if (aligned != null && aligned.isNotEmpty()) {
                    out += aligned
                    reporter.event(
                        ListenStatus.Event(
                            kind = ListenStatus.Event.Kind.Align,
                            title = song.title,
                            artist = song.artist,
                            count = aligned.size,
                        ),
                    )
                    reportProgress(end, ListenStatus.Phase.Writing)
                    continue
                }
            }
            val texts = slice.map { cleanLineText(it.text) }
            val repaired = repairWithAi(
                context = context,
                preferences = preferences,
                mediaMetadata = mediaMetadata,
                heardTexts = texts,
                allowSearch = true,
                onProgress = { done, _ ->
                    reportProgress(start + done, ListenStatus.Phase.Repairing)
                },
            )
            val chosen = repaired?.takeIf { it.size == texts.size } ?: texts
            for (i in slice.indices) {
                val lineText = cleanLineText(chosen[i])
                if (lineText.isBlank()) continue
                val heardLine = slice[i]
                val words = if (lineText.equals(cleanLineText(heardLine.text), ignoreCase = true)) {
                    heardLine.words.map { HeardWord(cleanLineText(it.text), it.startMs, it.endMs) }
                        .filter { it.text.isNotBlank() }
                } else {
                    fitText(lineText, heardLine.words)
                }
                if (words.isNotEmpty()) out += words
            }
            reportProgress(end, ListenStatus.Phase.Writing)
        }
        // a repair answer can still come back as one long merged row; split only rows far beyond a lyric line so a
        // normal long official line keeps its own break
        val readable = ArrayList<List<HeardWord>>(out.size)
        for (line in out) {
            val chars = line.sumOf { it.text.length + 1 }
            if (line.size > MaxLineWords * 2 || chars > MaxLyricLineChars * 2) {
                readable += splitPhrase(line)
            } else {
                readable += line
            }
        }
        return LyricsFinder.refineTiming(readable)
    }

    // puts corrected words on the heard line's own clock: the same word count keeps the exact heard times, any other
    // count shares the line's span by word length
    private fun fitText(text: String, heard: List<HeardWord>): List<HeardWord> {
        if (text.isBlank()) return emptyList()
        val pieces = text.split(Regex("\\s+")).filter { it.isNotBlank() }
        if (pieces.isEmpty()) return emptyList()
        if (pieces.size == heard.size) {
            return heard.mapIndexed { index, word -> HeardWord(pieces[index], word.startMs, word.endMs) }
        }
        return distribute(text, heard.first().startMs, heard.last().endMs)
    }

    // one word timed line, shared by the heard copy and the reference aligned copy
    private fun richLine(words: List<HeardWord>): String = buildString {
        if (words.isEmpty()) return@buildString
        append(stamp('[', words.first().startMs))
        words.forEachIndexed { index, word ->
            val first = word.text.firstOrNull()
            if (index > 0 && (first == null || first !in AttachedPunctuation)) append(' ')
            append(stamp('<', word.startMs))
            append(word.text)
        }
    }

    // every word takes its share of the line's real sung span, so the corrected text lights up with the voice
    private fun distribute(text: String, fromMs: Long, toMs: Long): List<HeardWord> {
        val pieces = text.split(Regex("\\s+")).filter { it.isNotBlank() }
        if (pieces.isEmpty()) return emptyList()
        val span = (toMs - fromMs).coerceAtLeast(pieces.size * MinWordMs)
        val totalChars = pieces.sumOf { it.length }.coerceAtLeast(1)
        var at = fromMs
        val words = ArrayList<HeardWord>(pieces.size)
        for (piece in pieces) {
            val share = piece.length.toFloat() / totalChars
            val end = (at + (span * share).toLong()).coerceAtLeast(at + MinWordMs)
            words += HeardWord(piece, at, end)
            at = end
        }
        return words
    }

    // a model that only times whole sentences still gets word timing: each word takes its share of the sentence's span
    private fun spreadWords(segments: List<SpeechToText.Word>): List<SpeechToText.Word> {
        val spread = ArrayList<SpeechToText.Word>(segments.size * 6)
        for (segment in segments) {
            val pieces = segment.text.split(Regex("\\s+")).filter { it.isNotBlank() }
            if (pieces.isEmpty()) continue
            if (pieces.size == 1 || segment.endMs <= segment.startMs) {
                spread += segment
                continue
            }
            val totalChars = pieces.sumOf { it.length }.coerceAtLeast(1)
            val span = (segment.endMs - segment.startMs).coerceAtLeast(pieces.size * MinWordMs)
            var at = segment.startMs
            for (piece in pieces) {
                val share = piece.length.toFloat() / totalChars
                val end = (at + (span * share).toLong()).coerceAtMost(segment.endMs)
                spread += SpeechToText.Word(piece, at, end)
                at = end
            }
        }
        return spread
    }

    private fun cleanWord(raw: String): String? {
        var text = raw.replace('\n', ' ').replace('\r', ' ').trim()
        text = text.replace(MusicNote, "").trim()
        if (text.isBlank()) return null
        // [Music], (Applause) and the like are not sung, so they never become a line
        if (NoiseTag.matches(text) && text.trim('[', '(', '（', ']', ')', '）').lowercase(Locale.ROOT) in NoiseWords) return null
        if (text.none { it.isLetterOrDigit() }) {
            // punctuation alone still belongs to the word before it
            return LyricsFinder.tidyText(text).ifBlank { null }
        }
        text = text.replace('<', ' ').replace('>', ' ').trim()
        return LyricsFinder.tidyText(text).ifBlank { null }
    }

    private fun cleanLineText(raw: String): String = LyricsFinder.tidyText(raw)

    /** The words a transcriber answer carries, whether it gave word times or only sentence sized pieces. */
    private fun answerText(result: SpeechToText.Result): String = buildString {
        if (result.words.isNotEmpty()) {
            result.words.forEach { append(it.text).append(' ') }
        } else {
            result.segments.forEach { append(it.text).append(' ') }
        }
    }.trim()

    private fun languageOf(result: SpeechToText.Result): String? =
        result.language?.lowercase(Locale.ROOT)?.substringBefore('-')?.takeIf { it.isNotBlank() && it != "null" }

    private fun confidence(result: SpeechToText.Result): Double = result.avgLogprob ?: 0.0

    /**
     * Whether a heard slice should be heard again in Vietnamese. A Vietnamese-named song answered in another script
     * or labelled as another language is always re-heard in Vietnamese and the better reading is chosen; another
     * Latin-titled song is re-heard only when the model was unsure of a non-Latin or non-Vietnamese Latin answer.
     * A confident foreign answer is a real language change inside a mashup and is kept.
     */
    private fun needsSecondHearing(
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
            // a Vietnamese-named song that came back labelled as another language is checked in Vietnamese too; the
            // confidence picker keeps the first reading for a genuinely foreign verse in a mashup
            if (language != null && language != "vi") return true
            return false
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
    private fun pickHearing(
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
    private fun isForeignScript(result: SpeechToText.Result, expectedScript: String?): Boolean {
        if (expectedScript == null) return false
        val text = answerText(result)
        if (text.isBlank()) return false
        if (LyricsFinder.scriptFamily(text) == expectedScript) return false
        return confidence(result) < DropForeignLogprob
    }

    /** An error no retry can fix: a rejected key, an unknown model or a spent daily quota would fail every slice. */
    private fun isFatalError(error: String?): Boolean {
        val text = error?.lowercase(Locale.ROOT) ?: return false
        return text.contains("401") || text.contains("403") || text.contains("404") ||
            text.contains("invalid api key") || text.contains("api key not valid") ||
            text.contains("model_not_found") || text.contains("model not found") ||
            text.contains("permission") || text.contains("blocked") ||
            text.contains("requests per day") || text.contains("rpd") ||
            text.contains("rate limit") || text.contains("rate_limit") || text.contains("429") ||
            text.contains("quota")
    }


    // whether the lines in hand say the same words as what was heard; tolerant, because a sung line never transcribes identically
    private fun agrees(existing: List<LyricsEntry>, heard: List<HeardWord>): Boolean {
        val written = existing.filter { !it.isBackground }.joinToString(" ") { it.text }
        val sung = heard.joinToString(" ") { it.text }
        if (written.length < 40 || sung.length < 40) return false
        val a = tokens(written)
        val b = tokens(sung)
        if (a.isEmpty() || b.isEmpty()) return false
        return a.intersect(b).size.toFloat() / min(a.size, b.size) >= AgreeRatio
    }

    private fun tokens(text: String): Set<String> = text.lowercase(Locale.ROOT)
        .replace(Regex("[^\\p{L}\\p{N}\\s]"), " ")
        .split(Regex("\\s+"))
        .filter { it.length >= 2 }
        .toSet()

    // Words are first cut into phrases at the pauses and punctuation the singer left, then phrases are packed into
    // lines. A line never splits a phrase at the character limit: when a phrase is too long for one line, the break
    // moves to its largest pause or punctuation mark, so a word like "chưa" is not left at the end of a line with
    // "hề" starting the next one.
    private fun groupLines(words: List<HeardWord>): List<List<HeardWord>> {
        if (words.isEmpty()) return emptyList()
        val phrases = ArrayList<MutableList<HeardWord>>()
        var phrase = ArrayList<HeardWord>()
        for (word in words) {
            val last = phrase.lastOrNull()
            if (last != null) {
                val gap = word.startMs - last.endMs
                val languageChange = LyricsFinder.scriptFamily(word.text) != LyricsFinder.scriptFamily(last.text) ||
                    languageSwitch(phrase, word)
                val breakPhrase = gap > LineGapMs ||
                    languageChange ||
                    last.text.endsSentence() ||
                    (last.text.endsClause() && phrase.size >= MinLineWords)
                if (breakPhrase) {
                    phrases += phrase
                    phrase = ArrayList()
                }
            }
            phrase += word
        }
        if (phrase.isNotEmpty()) phrases += phrase

        val lines = ArrayList<List<HeardWord>>()
        var current = ArrayList<HeardWord>()
        var length = 0
        fun flush() {
            if (current.isNotEmpty()) {
                lines += current
                current = ArrayList()
                length = 0
            }
        }
        for (part in phrases) {
            val partLength = part.sumOf { it.text.length + 1 }
            if (current.isNotEmpty()) {
                val previous = current.last()
                val gap = part.first().startMs - previous.endMs
                val languageChange =
                    LyricsFinder.scriptFamily(part.first().text) != LyricsFinder.scriptFamily(previous.text) ||
                        languageSwitch(current, part.first())
                if (gap > LineGapMs || languageChange) flush()
            }
            if (part.size > MaxLineWords || partLength > MaxLyricLineChars) {
                flush()
                lines += splitPhrase(part)
                continue
            }
            if (current.isNotEmpty() &&
                (current.size + part.size > MaxLineWords || length + partLength > MaxLyricLineChars)
            ) {
                flush()
            }
            current += part
            length += partLength
            if (part.last().text.endsSentence()) flush()
        }
        flush()
        return lines
    }

    // a Vietnamese line and an English line both use the Latin alphabet, so the script alone cannot see the switch
    // inside a mashup; a marked Vietnamese word next to an English one can
    private fun languageSwitch(line: List<HeardWord>, next: HeardWord): Boolean {
        if (line.isEmpty()) return false
        val nextVietnamese = LyricsFinder.looksVietnamese(next.text)
        val lineVietnamese = line.any { LyricsFinder.looksVietnamese(it.text) }
        if (nextVietnamese == lineVietnamese) return false
        val recent = line.takeLast(4)
            .flatMap { it.text.lowercase(Locale.ROOT).split(Regex("[^\\p{L}']+")) }
            .filter { it.isNotBlank() }
            .toSet()
        return if (nextVietnamese) recent.any { it in EnglishWords } else recent.any { it in VietnameseWords }
    }

    // one phrase too long for a line is cut at the best pause inside the allowed span, never at the raw character
    // limit, so a short gap in the middle of a phrase does not become a line break
    private fun splitPhrase(phrase: List<HeardWord>): List<List<HeardWord>> {
        val parts = ArrayList<List<HeardWord>>()
        var start = 0
        while (start < phrase.size) {
            var end = start
            var length = 0
            while (end < phrase.size && end - start < MaxLineWords) {
                val added = phrase[end].text.length + 1
                if (end > start && length + added > MaxLyricLineChars) break
                length += added
                end++
            }
            if (end == start) end++
            if (end < phrase.size && end > start + 1) {
                var best = end
                var bestScore = 0L
                val from = maxOf(start + 1, minOf(start + MinLineWords, end - 1))
                for (i in from until end) {
                    val gap = phrase[i].startMs - phrase[i - 1].endMs
                    val punctuation = when {
                        phrase[i - 1].text.endsSentence() -> 20_000L
                        phrase[i - 1].text.endsClause() -> 10_000L
                        else -> 0L
                    }
                    val score = punctuation + gap
                    if (score > bestScore) {
                        bestScore = score
                        best = i
                    }
                }
                end = best
            }
            parts += phrase.subList(start, end)
            start = end
        }
        return parts
    }

    private fun stamp(open: Char, ms: Long): String {
        val at = ms.coerceAtLeast(0L)
        // a line stamp is [mm:ss.xx], a word stamp is <mm:ss.xx>; the closing half is what lets the parser see them
        val close = if (open == '[') ']' else '>'
        return "%c%02d:%02d.%02d%c".format(
            Locale.ROOT,
            open,
            at / 60_000L,
            (at / 1_000L) % 60L,
            (at % 1_000L) / 10L,
            close,
        )
    }

    private fun String.endsSentence(): Boolean = lastOrNull() in setOf('.', '!', '?', '…', '。', '！', '？')

    private fun String.endsClause(): Boolean = lastOrNull() in setOf(',', ';', ':', '，', '；', '：')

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
        return cleanLineText(text.trim('-', '–', '—', '>', ' ').trim())
    }

    /**
     * Asks the chat model to put the official words back on lines that were misheard, using what it knows about the
     * song (or, with [allowSearch] on a provider that supports it, a live web search); it is also told to send each
     * section of a remix or mashup back to its own song. Returns one corrected string per heard line, an empty string
     * for a line that is not sung at all, or null when nothing could be repaired.
     */
    private suspend fun repairWithAi(
        context: Context,
        preferences: Preferences,
        mediaMetadata: MediaMetadata,
        heardTexts: List<String>,
        allowSearch: Boolean,
        onProgress: ((processed: Int, total: Int) -> Unit)? = null,
    ): List<String>? {
        if (heardTexts.isEmpty()) return null
        val providerId = preferences[AiProviderKey] ?: "OpenRouter"
        val provider = TranslationProviders.of(providerId)
        if (!provider.isAi) return null
        val apiKey = preferences[OpenRouterApiKey].orEmpty()
        if (!TranslationProviders.hasKeyFor(providerId, apiKey, preferences[DeeplApiKey].orEmpty())) return null
        val baseUrl = TranslationProviders.chatUrl(providerId, preferences[OpenRouterBaseUrlKey].orEmpty())
        val model = preferences[OpenRouterModelKey].orEmpty().ifBlank { provider.defaultModel }
        val canSearch = allowSearch && providerId == "OpenRouter"

        val out = ArrayList<String>(heardTexts.size)
        var repairedAny = false
        var index = 0
        var calls = 0
        onProgress?.invoke(0, heardTexts.size)
        while (index < heardTexts.size && calls < MaxRepairCalls) {
            val chunk = heardTexts.subList(index, minOf(index + RepairChunk, heardTexts.size))
            val answer = askRepair(chunk, mediaMetadata, apiKey, baseUrl, model, search = canSearch && calls == 0)
            val checked = if (answer != null) verifiedRepair(chunk, answer) else null
            if (checked != null) {
                out += checked
                repairedAny = true
            } else {
                // a chunk that could not be checked keeps the heard words with their own times
                out += chunk
            }
            index += chunk.size
            calls++
            onProgress?.invoke(index.coerceAtMost(heardTexts.size), heardTexts.size)
        }
        return out.takeIf { repairedAny && it.size == heardTexts.size }
    }

    /**
     * Checks every line the chat model sent back against the line that was actually heard. A line rewritten into
     * unrelated words (the model inventing official lyrics it does not know), a line that changed language, or a
     * line that grew or shrank out of shape is rejected and the heard line is kept instead. Null when nothing in
     * the chunk could be trusted.
     */
    private fun verifiedRepair(heardLines: List<String>, answer: List<String>): List<String>? {
        if (answer.size != heardLines.size) return null
        val out = ArrayList<String>(heardLines.size)
        var changed = 0
        for (index in heardLines.indices) {
            val heard = heardLines[index]
            val fixed = answer[index].trim()
            if (fixed.isBlank() || !repairAgrees(heard, fixed)) {
                out += heard
                continue
            }
            out += fixed
            if (!fixed.equals(heard, ignoreCase = true)) changed++
        }
        return out.takeIf { changed > 0 }
    }

    // at least two fifths of the shorter line's words must survive, compared without Vietnamese marks so a line
    // where whisper dropped the dấu and the model put them back still counts as the same words
    private fun repairAgrees(heard: String, fixed: String): Boolean {
        val a = checkWords(heard)
        val b = checkWords(fixed)
        if (a.isEmpty() || b.isEmpty()) return a.isEmpty() && b.isEmpty()
        if (LyricsFinder.scriptFamily(fixed) != LyricsFinder.scriptFamily(heard)) return false
        if (a == b) return true
        val small = min(a.size, b.size)
        val large = max(a.size, b.size)
        // a line that grew far beyond the heard one is the model merging the next line into it, not repairing it
        if (large > small * 2 + 2) return false
        if (fixed.count { it in ".!?…" } > heard.count { it in ".!?…" } + 1) return false
        val common = a.toSet().intersect(b.toSet()).size
        return common * 5 >= small * 2
    }

    private fun checkWords(text: String): List<String> = Normalizer.normalize(text, Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "")
        .replace('đ', 'd')
        .replace('Đ', 'D')
        .lowercase(Locale.ROOT)
        .replace(Regex("[^\\p{L}\\p{N}\\s]"), " ")
        .split(Regex("\\s+"))
        .filter { it.isNotEmpty() }

    // the prompt of the lyricist: official words where they are known, heard words kept where they are not
    private suspend fun askRepair(
        lines: List<String>,
        mediaMetadata: MediaMetadata,
        apiKey: String,
        baseUrl: String,
        model: String,
        search: Boolean,
    ): List<String>? {
        val numbered = lines.mapIndexed { index, line -> "${index + 1}. $line" }.joinToString("\n")
        val song = listOf(mediaMetadata.title, mediaMetadata.artists.joinToString { it.name })
            .filter { it.isNotBlank() }
            .joinToString(" — ")
            .take(200)
        val knowledge = if (search) {
            """
            Hãy dùng hiểu biết của bạn về lời chính thức của bài hát (và tìm kiếm web khi có thể) để nhận ra bài hát và sửa những từ bị nghe nhầm.
            Nếu đây là bản remix, mashup hay liên khúc nhiều bài: hãy nhận ra từng đoạn đang hát bài nào và dùng đúng lời chính thức của bài đó cho đoạn ấy.
            Chỉ thay lời khi bạn chắc chắn đó là lời chính thức của đúng bài hát này; nếu không chắc, trả lại nguyên văn dòng đã nghe.
            """.trimIndent()
        } else {
            """
            Bạn KHÔNG có công cụ tìm kiếm và không được tự nghĩ ra lời bài hát.
            Chỉ sửa những từ nghe nhầm, thiếu dấu, sai chính tả hoặc sai ngữ pháp rõ ràng dựa trên chính những từ đã nghe và các dòng xung quanh.
            TUYỆT ĐỐI không thay dòng bằng lời bạn nhớ hay suy đoán, không dịch, không thêm chữ không có trong bản thu.
            Nếu không chắc, trả lại nguyên văn dòng đã nghe.
            """.trimIndent()
        }
        val system = """
            Bạn là biên tập viên lời bài hát. Dưới đây là lời đã được nhận dạng tự động từ chính bản thu này; hãy sửa lại cho đúng những gì thực sự được hát.
            $knowledge
            Quy tắc bắt buộc:
            - Trả về DUY NHẤT một JSON array gồm đúng ${lines.size} chuỗi, đúng thứ tự từng dòng như đầu vào.
            - Mỗi chuỗi là lời đã sửa của đúng dòng đó. Không thêm dòng, không bớt dòng, không gộp hay tách dòng.
            - Dòng nào không phải lời hát (lời dẫn, quảng cáo, tiếng ồn, im lặng) thì trả về chuỗi rỗng "".
            - Không dịch, giữ nguyên ngôn ngữ gốc. Chỉ sửa chữ, chính tả, dấu câu cho đúng lời hát.
            - Không bịa thêm lời không được hát trong dòng đó.
        """.trimIndent()
        val user = """
            Bài hát: $song

            Các dòng đã nghe được, theo đúng thứ tự:
            $numbered
        """.trimIndent()
        val first = completeRepair(system, user, lines.size, apiKey, baseUrl, model, search)
        val answer = first
            ?: (if (search) completeRepair(system, user, lines.size, apiKey, baseUrl, model, false) else null)
            ?: return null
        return parseArray(answer)?.map { it.trim() }?.takeIf { it.size == lines.size }
    }

    private suspend fun completeRepair(
        system: String,
        user: String,
        lineCount: Int,
        apiKey: String,
        baseUrl: String,
        model: String,
        search: Boolean,
    ): String? = withTimeoutOrNull(if (search) 90_000L else 60_000L) {
        try {
            OpenRouterService.complete(
                systemPrompt = system,
                userPrompt = user,
                apiKey = apiKey,
                baseUrl = baseUrl,
                model = model,
                maxTokens = (lineCount * 90 + 400).coerceAtMost(8_000),
                temperature = 0.1,
                webSearch = search,
            ).getOrNull()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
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
            try {
                OpenRouterService.complete(
                    systemPrompt = system,
                    userPrompt = user,
                    apiKey = apiKey,
                    baseUrl = baseUrl,
                    model = model,
                    maxTokens = (chunk.size * 80 + 300).coerceAtMost(8_000),
                    temperature = 0.15,
                ).getOrNull()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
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
            (0 until array.length()).map { if (array.isNull(it)) "" else array.optString(it).trim() }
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

    private val LeadingMarkers = Regex("""^\s*(>>|►|▶|[-–—]\s)+""")
    private val MusicNote = Regex("""[♪♫♬♩]+""")
    private val SpeakerPrefix = Regex("""^\s*[A-Z][\p{L} .'-]{1,20}:\s+""")
    private val NoiseTag = Regex("""[\[(（]([^\])）]{1,30})[\])）]""")
    private val NoiseWords = setOf(
        "music", "applause", "laughter", "laughs", "instrumental", "intro", "outro", "silence",
        "sound", "noise", "cheering", "audience", "nhạc", "vỗ tay", "im lặng",
    )
    private val AttachedPunctuation = setOf(',', '.', ';', ':', '!', '?', '…', ')', ']', '}', '”', '’', '%')

    // words that make the language of a sung phrase clear when a mashup switches between English and Vietnamese
    // without changing the alphabet
    private val EnglishWords = setOf(
        "baby", "please", "don't", "dont", "hold", "touch", "me", "you", "love", "yeah", "oh", "the", "and",
        "my", "your", "we", "she", "he", "it", "is", "are", "go", "down", "night", "day", "girl", "boy",
        "no", "not", "can't", "cant", "won't", "wont", "let", "all",
    )
    private val VietnameseWords = setOf(
        "anh", "em", "mình", "người", "yêu", "nhớ", "quên", "được", "chưa", "vẫn", "còn", "sao", "này", "đó",
        "thì", "mà", "cho", "khi", "trong", "lòng", "tôi", "bạn", "về", "với", "đã", "đang", "sẽ", "như",
        "vào", "ra", "đi",
    )

    private const val MinLines = 2
    private const val MaxLines = 900
    private const val CleanChunk = 60
    private const val MaxCleanChunks = 5
    private const val MaxLineChars = 84
    private const val SplitAtChars = 58
    private const val MergeGapMs = 900L
    private const val MissRetryMs = 10 * 60_000L

    // listening: the shortest stretch worth keeping, and how the heard words are folded into lines
    private const val MinHeardWords = 5
    private const val MinWordMs = 120L
    private const val BoundarySkipMs = 1_200L
    private const val LineGapMs = 650L
    private const val MaxLineWords = 12
    private const val MinLineWords = 4
    private const val MaxLyricLineChars = 46
    // a slice whose answer was shaky (below this log probability) in the wrong writing system is heard again in the
    // song's own language; one below the second bar is dropped rather than written into the lyrics
    private const val RetryLogprob = -0.55
    private const val DropForeignLogprob = -0.9
    // at most 5% of the words may differ: below that the lyrics in hand are treated as right and nothing is replaced
    private const val AgreeRatio = 0.95f
    private const val GoodEnoughRatio = 0.95f
    // the repair pass works a block of lines at a time, like the old clean pass, so no answer gets cut off
    private const val RepairChunk = 50
    private const val MaxRepairCalls = 12
    // the first 3-5 heard lines name the song; 2 lines from another song mark a remix / mashup stretch
    private const val ProbeLines = 5
    private const val MixSwitchLines = 2
    private const val MaxSegmentLookups = 16
    private const val CanonicalProbeMatch = 0.5f
}
