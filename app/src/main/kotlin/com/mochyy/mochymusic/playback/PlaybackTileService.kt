package com.mochyy.mochymusic.playback

import android.content.ComponentName
import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.mochyy.mochymusic.R

/**
 * Play/pause from the notification shade. The tile talks to the running session the
 * same way any other controller does, so it works while Mochy is in the background.
 */
class PlaybackTileService : TileService() {
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private val pending = mutableListOf<(MediaController) -> Unit>()

    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) = updateTile()
    }

    override fun onStartListening() {
        super.onStartListening()
        withController { updateTile() }
    }

    override fun onStopListening() {
        releaseController()
        super.onStopListening()
    }

    override fun onDestroy() {
        releaseController()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        withController { active ->
            if (active.isPlaying) active.pause() else active.play()
            updateTile()
        }
    }

    /** runs now when the controller is ready, and once it connects otherwise */
    private fun withController(block: (MediaController) -> Unit) {
        controller?.let {
            block(it)
            return
        }
        pending += block
        if (controllerFuture != null) return
        val future = MediaController.Builder(
            this,
            SessionToken(this, ComponentName(this, MusicService::class.java)),
        ).buildAsync()
        controllerFuture = future
        future.addListener(
            {
                val connected = runCatching { future.get() }.getOrNull()
                if (connected == null) {
                    pending.clear()
                    controllerFuture = null
                    return@addListener
                }
                controller = connected
                connected.addListener(listener)
                val calls = pending.toList()
                pending.clear()
                calls.forEach { it(connected) }
                updateTile()
            },
            ContextCompat.getMainExecutor(this),
        )
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        val playing = controller?.isPlaying == true
        tile.state = if (playing) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "Mochy"
        tile.icon = Icon.createWithResource(this, if (playing) R.drawable.pause else R.drawable.play)
        tile.updateTile()
    }

    private fun releaseController() {
        controller?.removeListener(listener)
        controller = null
        pending.clear()
        controllerFuture?.let { future -> runCatching { MediaController.releaseFuture(future) } }
        controllerFuture = null
    }
}
