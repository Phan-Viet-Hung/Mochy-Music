// progress of a vibe scan: the map screen can come and go while the service keeps listening

package com.mochyy.mochymusic.vibe

data class VibeScanProgress(
    val done: Int,
    val total: Int,
    val active: Boolean,
    /** Every point read so far in this run, so the map can draw stars as they arrive. */
    val results: Map<String, VibePoint> = emptyMap(),
)
