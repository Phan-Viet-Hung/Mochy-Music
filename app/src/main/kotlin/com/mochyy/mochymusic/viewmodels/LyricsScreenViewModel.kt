// LyricsScreenViewModel.kt

package com.mochyy.mochymusic.viewmodels

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mochyy.mochymusic.db.MusicDatabase
import com.mochyy.mochymusic.db.entities.LyricsEntity
import com.mochyy.mochymusic.lyrics.AiLyrics
import com.mochyy.mochymusic.lyrics.LyricsHelper
import com.mochyy.mochymusic.models.MediaMetadata
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class LyricsScreenViewModel
@Inject
constructor(
    @ApplicationContext private val context: Context,
    private val lyricsHelper: LyricsHelper,
    // exposed so the lyrics screen can hand it to the translation helper which saves a finished translation against the sogn row
    val database: MusicDatabase,
) : ViewModel() {
    private val requestedIds = mutableSetOf<String>()

    private val _aiWorking = MutableStateFlow(false)
    val aiWorking: StateFlow<Boolean> = _aiWorking.asStateFlow()

    // true after a run that found nothing to listen to, so the page can say so instead of waiting forever
    private val _aiEmpty = MutableStateFlow(false)
    val aiEmpty: StateFlow<Boolean> = _aiEmpty.asStateFlow()

    private var aiJob: Job? = null

    /** The listener asking by hand: ignore the source cache and try the captions again. */
    fun writeAiLyrics(mediaMetadata: MediaMetadata) {
        if (aiJob?.isActive == true) return
        _aiWorking.value = true
        _aiEmpty.value = false
        AiLyrics.clearProgress()
        val job = viewModelScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            val self = coroutineContext[Job]
            try {
                // a copy from a real lyrics source is checked as a title lookup hint before the online search; an
                // older AI-written copy is not treated as official words
                val existingRow = database.lyrics(mediaMetadata.id).first()
                val existing = existingRow?.lyrics?.takeIf { existingRow.provider != AiLyrics.ProviderName }
                val written = AiLyrics.generate(context, mediaMetadata, existingLyrics = existing, force = true)
                if (written != null && written.lyrics.isNotBlank() && written.lyrics != LyricsEntity.LYRICS_NOT_FOUND) {
                    database.query {
                        upsert(LyricsEntity.fromLookup(mediaMetadata.id, written.lyrics, written.provider))
                    }
                } else {
                    _aiEmpty.value = true
                }
            } catch (e: CancellationException) {
                // stopped by hand: keep whatever lyrics were already on screen
                throw e
            } finally {
                AiLyrics.clearLiveProgress()
                if (aiJob === self) {
                    aiJob = null
                    _aiWorking.value = false
                }
            }
        }
        aiJob = job
        job.start()
    }

    /** Stops the listener by hand, cancelling audio reading, transcription and the online lyric lookup. */
    fun stopAiLyrics() {
        val job = aiJob ?: return
        aiJob = null
        job.cancel()
        _aiWorking.value = false
        _aiEmpty.value = false
        AiLyrics.clearProgress()
    }

    fun ensureLyricsLoaded(mediaMetadata: MediaMetadata) {
        val id = mediaMetadata.id
        if (!requestedIds.add(id)) return

        viewModelScope.launch(Dispatchers.IO) {
            val existing = database.lyrics(id).first()
            // youlyplus once cached syllables split by spaces ("wa nt yo u"), so a copy that still reads that way is fetched again once
            val staleSyllableSplit = existing != null &&
                existing.provider in SyllableFixedProviders &&
                com.mochyy.mochymusic.lyrics.LyricsUtils.isSyllableSplit(existing.lyrics)
            // lyrics kept from a source the app no longer asks are fetched again from the ones it does
            val retiredSource = existing != null && existing.provider in RetiredProviders
            // word lifted rows written before the stamps had their closing brackets cannot be parsed, so the sources
            // are asked again instead of leaving raw markers on screen; AI listening stays manual-only
            val brokenAiRichSync = existing != null && existing.provider == AiLyrics.ProviderName &&
                com.mochyy.mochymusic.lyrics.LyricsUtils.isBrokenRichSync(existing.lyrics)
            if (existing != null && existing.stillStands() && !staleSyllableSplit && !retiredSource && !brokenAiRichSync) return@launch

            val lyricsWithProvider = lyricsHelper.getLyrics(mediaMetadata)
            // nothing was asked: not a "not found" to keep
            if (lyricsWithProvider.provider == com.mochyy.mochymusic.lyrics.LyricsHelper.NoConnectionProvider) return@launch
            database.query {
                upsert(LyricsEntity.fromLookup(id, lyricsWithProvider.lyrics, lyricsWithProvider.provider))
            }
        }
    }
}

private val SyllableFixedProviders = setOf("YouLyPlus")

// sources taken out of the app; what they left in the lyrics cache is replaced the next time it's shown
private val RetiredProviders = setOf("Paxsenix")
