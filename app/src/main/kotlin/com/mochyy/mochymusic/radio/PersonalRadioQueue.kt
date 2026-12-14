// the station itself: a queue that keeps choosing from the library with the dj's rules instead of shuffling blindly

package com.mochyy.mochymusic.radio

import androidx.media3.common.MediaItem
import com.mochyy.mochymusic.db.MusicDatabase
import com.mochyy.mochymusic.db.entities.Song
import com.mochyy.mochymusic.extensions.toMediaItem
import com.mochyy.mochymusic.models.MediaMetadata
import com.mochyy.mochymusic.playback.queues.Queue
import com.mochyy.mochymusic.vibe.VibePoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.time.Duration
import java.time.LocalDateTime

class PersonalRadioQueue(
    private val database: MusicDatabase,
    val config: RadioConfig,
    private val vibes: Map<String, VibePoint>,
    private val startSongId: String? = null,
) : Queue {
    override val preloadItem: MediaMetadata? = null
    override val continuesAsRadio = false
    // a station the listener asked for keeps finding more, whatever the autoplay switch says about albums
    override val isSongRadio = true

    private var picker: RadioPicker? = null
    private val queued = mutableSetOf<String>()
    private var exhausted = false

    override suspend fun getInitialStatus(): Queue.Status = withContext(Dispatchers.IO) {
        val songs = runCatching { database.songsByRowIdAsc().first() }.getOrDefault(emptyList())
        if (songs.isEmpty()) {
            return@withContext Queue.Status(title = stationTitle(), items = emptyList(), mediaItemIndex = 0)
        }
        val recent = recentListening()
        val activePicker = RadioPicker(songs, vibes, config, recent.first, recent.second)
        picker = activePicker
        val picked = activePicker.next(InitialPicks).toMutableList()
        val startSong = startSongId?.let { id -> songs.firstOrNull { it.id == id } }
        if (startSong != null && picked.none { it.id == startSong.id }) picked.add(0, startSong)
        val items = picked.map { it.toMediaItem() }
        queued += picked.map { it.id }
        Queue.Status(
            title = stationTitle(),
            items = items,
            mediaItemIndex = 0,
        )
    }

    override fun hasNextPage(): Boolean = !exhausted

    override suspend fun nextPage(): List<MediaItem> = withContext(Dispatchers.IO) {
        var activePicker = picker ?: run {
            val songs = runCatching { database.songsByRowIdAsc().first() }.getOrDefault(emptyList())
            if (songs.isEmpty()) return@withContext emptyList()
            val recent = recentListening()
            RadioPicker(songs, vibes, config, recent.first, recent.second).also { picker = it }
        }
        var picked = activePicker.next(PageSize)
        if (picked.isEmpty()) {
            // the dj has played through the library: start a new pass from today's listening instead of stopping the station
            val songs = runCatching { database.songsByRowIdAsc().first() }.getOrDefault(emptyList())
            if (songs.isEmpty()) return@withContext emptyList()
            val recent = recentListening()
            activePicker = RadioPicker(songs, vibes, config, recent.first, recent.second)
            picker = activePicker
            queued.clear()
            picked = activePicker.next(PageSize)
        }
        if (picked.isEmpty()) {
            exhausted = true
            return@withContext emptyList()
        }
        picked.filter { it.id !in queued }
            .onEach { queued += it.id }
            .map { it.toMediaItem() }
    }

    /** What the dj says when a song starts, already shaped for this persona. */
    fun lineFor(title: String, artist: String, bpm: Int?): String =
        config.persona.talkLine(title, artist, bpm)

    private fun stationTitle(): String = "Đài của ${config.persona.displayName}"

    /** Songs played very recently are skipped, and the newer a play is the less it wants to come back. */
    private suspend fun recentListening(): Pair<Set<String>, Map<String, Int>> {
        val events = runCatching { database.recentEvents(80).first() }.getOrDefault(emptyList())
        val now = LocalDateTime.now()
        val excluded = HashSet<String>()
        val ranks = HashMap<String, Int>()
        events.forEachIndexed { index, event ->
            ranks.putIfAbsent(event.event.songId, index)
            val minutes = runCatching { Duration.between(event.event.timestamp, now).toMinutes() }.getOrDefault(Long.MAX_VALUE)
            if (minutes in 0..RecentMinutes) excluded += event.event.songId
        }
        return excluded to ranks
    }

    private companion object {
        const val InitialPicks = 14
        const val PageSize = 12
        const val RecentMinutes = 90L
    }
}
