package com.mochyy.mochymusic.playback

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Loops one stretch of the current song: playback jumps back to A once it reaches B.
 * A and B belong to the song they were set on, so a song change clears them.
 * Used for practising a phrase, a solo or a pronunciation line over and over.
 */
class AbRepeat(private val scope: CoroutineScope, var player: Player) : Player.Listener {
    var startMs by mutableLongStateOf(-1L)
        private set

    var endMs by mutableLongStateOf(-1L)
        private set

    private var loopJob: Job? = null

    val hasStart: Boolean get() = startMs >= 0L
    val isActive: Boolean get() = startMs >= 0L && endMs > startMs

    fun setStart(positionMs: Long) {
        startMs = positionMs.coerceAtLeast(0L)
        // a stale B behind the new A would make a backwards loop
        if (endMs <= startMs) endMs = -1L
        restartLoop()
    }

    fun setEnd(positionMs: Long) {
        if (!hasStart || positionMs <= startMs) return
        endMs = positionMs
        restartLoop()
    }

    fun clear() {
        startMs = -1L
        endMs = -1L
        loopJob?.cancel()
        loopJob = null
    }

    /** the loop only exists while both points are set; clearing keeps playback where it is */
    private fun restartLoop() {
        loopJob?.cancel()
        loopJob = null
        if (!isActive) return
        loopJob = scope.launch {
            while (isActive) {
                if (player.currentPosition >= endMs - 20L) {
                    player.seekTo(startMs)
                }
                delay(120L)
            }
        }
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        clear()
    }
}
