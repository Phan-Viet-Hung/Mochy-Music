// local cache and MediaPlayer playback for synthesized dj lines; Android TTS stays in DjVoice,
// while this class only deals with short audio files returned by the remote providers

package com.mochyy.mochymusic.radio.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import java.io.File

class DjVoiceCache(context: Context) {
    private val dir = File(context.applicationContext.cacheDir, "dj-voice")

    fun find(key: String): File? {
        if (!dir.isDirectory) return null
        return dir.listFiles()?.firstOrNull {
            it.isFile && it.name.startsWith("$key.") && !it.name.endsWith(".tmp") && it.length() > 0
        }
    }

    fun put(key: String, audio: DjSpeechAudio): File {
        if (!dir.isDirectory) dir.mkdirs()
        val target = File(dir, "$key.${audio.extension}")
        val temp = File(dir, ".$key.tmp")
        try {
            temp.writeBytes(audio.bytes)
            if (target.exists()) target.delete()
            if (!temp.renameTo(target)) {
                target.writeBytes(audio.bytes)
                temp.delete()
            }
        } catch (e: Exception) {
            runCatching { temp.delete() }
            target.writeBytes(audio.bytes)
        }
        trim()
        return target
    }

    private fun trim() {
        val files = dir.listFiles()?.filter { it.isFile && !it.name.endsWith(".tmp") }?.sortedByDescending { it.lastModified() } ?: return
        var total = 0L
        files.forEachIndexed { index, file ->
            total += file.length()
            if (index >= MaxFiles || total > MaxBytes) {
                runCatching { file.delete() }
            }
        }
    }

    private companion object {
        const val MaxFiles = 80
        const val MaxBytes = 24L * 1024 * 1024
    }
}

class DjVoicePlayer {
    private var player: MediaPlayer? = null
    private var activeOnStart: (() -> Unit)? = null
    private var activeOnDone: (() -> Unit)? = null
    private var activeOnError: ((String) -> Unit)? = null

    /** Starts asynchronous playback; onStart fires when the audio really begins. */
    fun play(
        file: File,
        onStart: () -> Unit,
        onDone: () -> Unit,
        onError: (String) -> Unit,
    ): Boolean {
        releaseCurrent()
        val media = try {
            MediaPlayer()
        } catch (e: Exception) {
            onError(e.message ?: "MediaPlayer unavailable")
            return false
        }
        player = media
        activeOnStart = onStart
        activeOnDone = onDone
        activeOnError = onError
        return try {
            media.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            media.setDataSource(file.absolutePath)
            media.setOnPreparedListener { mp ->
                if (player !== mp) return@setOnPreparedListener
                activeOnStart?.invoke()
                runCatching { mp.start() }.onFailure { fail(mp, it.message ?: "Playback failed") }
            }
            media.setOnCompletionListener { mp ->
                if (player !== mp) return@setOnCompletionListener
                finish(mp)
            }
            media.setOnErrorListener { mp, what, extra ->
                if (player === mp) fail(mp, "Playback error $what/$extra")
                true
            }
            media.prepareAsync()
            true
        } catch (e: Exception) {
            fail(media, e.message ?: "Playback failed")
            false
        }
    }

    fun stop() {
        val media = player ?: return
        val done = activeOnDone
        clear(media)
        done?.invoke()
    }

    fun release() {
        stop()
    }

    private fun finish(media: MediaPlayer) {
        if (player !== media) return
        val done = activeOnDone
        clear(media)
        done?.invoke()
    }

    private fun fail(media: MediaPlayer, message: String) {
        if (player !== media) return
        val error = activeOnError
        clear(media)
        error?.invoke(message)
    }

    private fun clear(media: MediaPlayer) {
        if (player === media) {
            player = null
            activeOnStart = null
            activeOnDone = null
            activeOnError = null
        }
        runCatching { media.setOnPreparedListener(null) }
        runCatching { media.setOnCompletionListener(null) }
        runCatching { media.setOnErrorListener(null) }
        runCatching { media.release() }
    }

    private fun releaseCurrent() {
        val media = player ?: return
        clear(media)
    }
}
