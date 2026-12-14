package com.mochyy.mochymusic.bookmark

import android.content.Context

/**
 * Little timestamps a person drops into a song or a podcast, kept per song id in
 * shared preferences so they survive restarts without a database migration.
 */
object SongBookmarks {
    private const val PrefsName = "song_bookmarks"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PrefsName, Context.MODE_PRIVATE)

    private fun key(songId: String) = "song_$songId"

    fun times(context: Context, songId: String): List<Long> =
        prefs(context).getString(key(songId), null)
            ?.split(',')
            ?.mapNotNull { it.trim().toLongOrNull() }
            ?.filter { it >= 0L }
            ?.sorted()
            .orEmpty()

    fun add(context: Context, songId: String, positionMs: Long): List<Long> {
        val position = positionMs.coerceAtLeast(0L)
        val current = times(context, songId)
        // a second tap near an existing mark moves nothing; keep the list clean
        val next = if (current.any { kotlin.math.abs(it - position) < 1_000L }) {
            current
        } else {
            (current + position).sorted()
        }
        save(context, songId, next)
        return next
    }

    fun remove(context: Context, songId: String, positionMs: Long): List<Long> {
        val next = times(context, songId).filter { it != positionMs }
        save(context, songId, next)
        return next
    }

    fun clear(context: Context, songId: String) {
        prefs(context).edit().remove(key(songId)).apply()
    }

    private fun save(context: Context, songId: String, times: List<Long>) {
        prefs(context).edit()
            .putString(key(songId), times.joinToString(","))
            .apply()
    }

    fun format(millis: Long): String {
        val totalSeconds = (millis / 1000L).coerceAtLeast(0L)
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            "%d:%02d:%02d".format(hours, minutes, seconds)
        } else {
            "%d:%02d".format(minutes, seconds)
        }
    }
}
