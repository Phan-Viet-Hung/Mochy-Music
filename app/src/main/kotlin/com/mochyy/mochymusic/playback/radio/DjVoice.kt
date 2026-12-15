// the virtual dj's voice: a small wrapper over android's tts that keeps a line until the engine is awake,
// falls back to another installed voice when vietnamese is missing, and never leaves the music ducked

package com.mochyy.mochymusic.playback.radio

import android.content.Context
import android.media.AudioAttributes
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

class DjVoice(context: Context) {
    enum class Status { IDLE, PREPARING, READY, UNAVAILABLE }

    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val _status = MutableStateFlow(Status.IDLE)
    val status: StateFlow<Status> = _status.asStateFlow()

    private var engine: TextToSpeech? = null
    private var preparing = false
    private var failedAt = 0L
    private var activeId: String? = null
    private var activeOnStart: (() -> Unit)? = null
    private var activeOnDone: (() -> Unit)? = null
    private var pending: Utterance? = null

    private class Utterance(
        val text: String,
        val pitch: Float,
        val rate: Float,
        val onStart: () -> Unit,
        val onDone: () -> Unit,
    )

    private val listener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {
            main.post { if (utteranceId == activeId) activeOnStart?.invoke() }
        }

        override fun onDone(utteranceId: String?) {
            main.post { finish(utteranceId) }
        }

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) {
            main.post { finish(utteranceId) }
        }

        override fun onStop(utteranceId: String?, interrupted: Boolean) {
            main.post { finish(utteranceId) }
        }
    }

    private val pendingTimeout = Runnable {
        val waiting = pending ?: return@Runnable
        pending = null
        if (_status.value != Status.READY) {
            failedAt = SystemClock.elapsedRealtime()
            _status.value = Status.UNAVAILABLE
            waiting.onDone()
        }
    }

    /** Warms the engine up as soon as a station starts, so the first line is not swallowed by initialisation. */
    fun prepare() {
        if (engine != null || preparing) {
            // a phone that had no voice can gain one while the app is open; try again, but not on every line
            if (_status.value == Status.UNAVAILABLE && SystemClock.elapsedRealtime() - failedAt > RetryFailedMs) {
                releaseEngine()
                prepare()
            }
            return
        }
        preparing = true
        _status.value = Status.PREPARING
        engine = try {
            TextToSpeech(appContext) { result -> main.post { onInit(result) } }
        } catch (e: Exception) {
            preparing = false
            markUnavailable()
            null
        }
    }

    private fun onInit(result: Int) {
        preparing = false
        val tts = engine ?: return
        if (result != TextToSpeech.SUCCESS) {
            markUnavailable()
            return
        }
        runCatching {
            tts.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
        }
        tts.setOnUtteranceProgressListener(listener)
        // vietnamese first; if the phone has no vietnamese data, any installed voice is better than a silent dj
        val language = pickLanguage(tts)
        if (language == null) {
            markUnavailable()
            return
        }
        _status.value = Status.READY
        main.removeCallbacks(pendingTimeout)
        pending?.let { waiting ->
            pending = null
            speakNow(waiting)
        }
    }

    private fun pickLanguage(tts: TextToSpeech): Locale? {
        val candidates = listOf(
            Locale("vi", "VN"),
            Locale("vi"),
            Locale.getDefault(),
            Locale.US,
            Locale.UK,
        )
        for (locale in candidates.distinctBy { it.language + "-" + it.country }) {
            val availability = runCatching { tts.isLanguageAvailable(locale) }.getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
            if (availability < TextToSpeech.LANG_AVAILABLE) continue
            val chosen = runCatching { tts.setLanguage(locale) }.getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
            if (chosen != TextToSpeech.LANG_MISSING_DATA && chosen != TextToSpeech.LANG_NOT_SUPPORTED) return locale
        }
        return null
    }

    /** True when a line was accepted: it is spoken now, or as soon as the engine finishes waking up. */
    fun speak(
        text: String,
        pitch: Float,
        rate: Float,
        onStart: () -> Unit,
        onDone: () -> Unit,
    ): Boolean {
        if (text.isBlank()) return false
        prepare()
        val line = Utterance(
            text = text,
            pitch = pitch.coerceIn(0.6f, 1.4f),
            rate = rate.coerceIn(0.7f, 1.2f),
            onStart = onStart,
            onDone = onDone,
        )
        if (_status.value == Status.READY) {
            return speakNow(line)
        }
        if (_status.value == Status.UNAVAILABLE) {
            main.post(onDone)
            return false
        }
        // still initialising: keep only the newest line, and give the engine a moment before giving up
        pending?.let { old -> main.post(old.onDone) }
        pending = line
        main.removeCallbacks(pendingTimeout)
        main.postDelayed(pendingTimeout, PendingTimeoutMs)
        return true
    }

    fun stop() {
        pending?.let { waiting ->
            pending = null
            waiting.onDone()
        }
        main.removeCallbacks(pendingTimeout)
        stopInternal()
    }

    fun release() {
        pending?.let { waiting ->
            pending = null
            waiting.onDone()
        }
        main.removeCallbacks(pendingTimeout)
        stopInternal()
        releaseEngine()
        _status.value = Status.IDLE
    }

    private fun speakNow(line: Utterance): Boolean {
        val tts = engine ?: return false
        if (_status.value != Status.READY) return false
        stopInternal()
        tts.setPitch(line.pitch)
        tts.setSpeechRate(line.rate)
        val id = "mochy-dj-${System.nanoTime()}"
        activeId = id
        activeOnStart = line.onStart
        activeOnDone = line.onDone
        val result = runCatching { tts.speak(line.text, TextToSpeech.QUEUE_FLUSH, null, id) }
            .getOrDefault(TextToSpeech.ERROR)
        if (result != TextToSpeech.SUCCESS) {
            activeId = null
            activeOnStart = null
            activeOnDone = null
            line.onDone()
            return false
        }
        return true
    }

    private fun stopInternal() {
        val wasActive = activeId != null
        runCatching { engine?.stop() }
        activeId = null
        activeOnStart = null
        val done = activeOnDone
        activeOnDone = null
        if (wasActive) done?.invoke()
    }

    private fun finish(utteranceId: String?) {
        if (utteranceId != activeId) return
        activeId = null
        activeOnStart = null
        val done = activeOnDone
        activeOnDone = null
        done?.invoke()
    }

    private fun markUnavailable() {
        failedAt = SystemClock.elapsedRealtime()
        _status.value = Status.UNAVAILABLE
    }

    private fun releaseEngine() {
        preparing = false
        runCatching { engine?.shutdown() }
        engine = null
        activeId = null
        activeOnStart = null
        activeOnDone = null
    }

    private companion object {
        const val PendingTimeoutMs = 6_000L
        const val RetryFailedMs = 8_000L
    }
}
