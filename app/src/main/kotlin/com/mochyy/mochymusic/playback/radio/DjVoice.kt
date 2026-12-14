// the virtual dj's voice: a small wrapper over android's tts that refuses to pretend when no vietnamese voice is installed

package com.mochyy.mochymusic.playback.radio

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

class DjVoice(context: Context) {
    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private var engine: TextToSpeech? = null
    private var ready = false
    private var activeId: String? = null
    private var onDone: (() -> Unit)? = null

    private val listener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) = Unit

        override fun onDone(utteranceId: String?) {
            main.post { finish(utteranceId) }
        }

        @Suppress("OVERRIDE_DEPRECATION")
        override fun onError(utteranceId: String?) {
            main.post { finish(utteranceId) }
        }

        override fun onStop(utteranceId: String?, interrupted: Boolean) {
            main.post { finish(utteranceId) }
        }
    }

    /** Warms the engine up as soon as a station starts, so the first line is not swallowed by initialisation. */
    fun prepare() {
        if (engine != null) return
        engine = TextToSpeech(appContext) { status ->
            main.post {
                val tts = engine ?: return@post
                if (status != TextToSpeech.SUCCESS) {
                    ready = false
                    return@post
                }
                val vietnamese = Locale("vi", "VN")
                val available = tts.isLanguageAvailable(vietnamese) >= TextToSpeech.LANG_AVAILABLE
                if (!available) {
                    // no point reading vietnamese with an english voice; the station still leaves its lines in the ui
                    ready = false
                    return@post
                }
                val result = tts.setLanguage(vietnamese)
                if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
                    ready = false
                    return@post
                }
                tts.setOnUtteranceProgressListener(listener)
                ready = true
            }
        }
    }

    /** True when a line actually started; [onDone] runs when it ends, errors or is stopped. */
    fun speak(text: String, pitch: Float, rate: Float, onDone: () -> Unit): Boolean {
        prepare()
        val tts = engine ?: return false
        if (!ready) return false
        if (text.isBlank()) return false
        // a new line replaces whatever is still being read, and the old one's callback restores the music
        stopInternal()
        tts.setPitch(pitch.coerceIn(0.6f, 1.4f))
        tts.setSpeechRate(rate.coerceIn(0.7f, 1.2f))
        val id = "mochy-dj-${System.nanoTime()}"
        activeId = id
        this.onDone = onDone
        val result = tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
        if (result != TextToSpeech.SUCCESS) {
            activeId = null
            this.onDone = null
            onDone()
            return false
        }
        return true
    }

    fun stop() {
        stopInternal()
    }

    fun release() {
        stopInternal()
        runCatching { engine?.shutdown() }
        engine = null
        ready = false
    }

    private fun stopInternal() {
        runCatching { engine?.stop() }
        activeId = null
        val callback = onDone
        onDone = null
        callback?.invoke()
    }

    private fun finish(utteranceId: String?) {
        if (utteranceId != activeId) return
        activeId = null
        val callback = onDone
        onDone = null
        callback?.invoke()
    }
}
