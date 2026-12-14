// the small, cheap-to-keep half of a track analysis: just what the vibe map and the radio need

package com.mochyy.mochymusic.vibe

/** One song's audio character, read from the first stretch of the song and kept on disk. */
data class VibePoint(
    /** 0..1, how loud and busy the song is. */
    val energy: Float,
    /** 0..1, how strongly the pulse invites movement. */
    val danceability: Float,
    /** 0..1, how much high end and air the song has. */
    val brightness: Float,
    /** 0..1, how much of the weight sits in the bass. */
    val bassWeight: Float,
    /** minor-key songs lean more nocturnal on the map. */
    val minor: Boolean,
    val bpm: Int?,
    val key: String?,
    /** 0..1, how much of the song is carried by a lead voice. */
    val vocal: Float?,
    val analyzedMs: Long,
)
