// the radio dj's speaker: plays neural voice audio through MediaPlayer, keeps a small cache, and
// falls back to Android TTS so the station never goes silent when a network key or request fails

package com.mochyy.mochymusic.radio.voice

import android.content.Context
import com.mochyy.mochymusic.playback.radio.DjVoice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

enum class DjSpeakerPhase { IDLE, SYNTHESIZING, SPEAKING }

class DjSpeaker(context: Context) {
    private val appContext = context.applicationContext
    private val android = DjVoice(appContext)
    private val client = DjVoiceClient()
    private val cache = DjVoiceCache(appContext)
    private val player = DjVoicePlayer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var token = 0
    private var job: Job? = null
    private var activeStart: (() -> Unit)? = null
    private var activeDone: (() -> Unit)? = null

    private val _phase = MutableStateFlow(DjSpeakerPhase.IDLE)
    val phase: StateFlow<DjSpeakerPhase> = _phase.asStateFlow()

    private val _previewing = MutableStateFlow(false)
    val previewing: StateFlow<Boolean> = _previewing.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _activeLabel = MutableStateFlow<String?>(null)
    val activeLabel: StateFlow<String?> = _activeLabel.asStateFlow()

    val androidStatus: StateFlow<DjVoice.Status> get() = android.status

    /** Warm the engine that will speak first, so the opening line is not swallowed by initialisation. */
    fun prepare(settings: DjSpeechSettings) {
        if (settings.engine == DjVoiceEngine.ANDROID || settings.fallbackToSystem) android.prepare()
    }

    /**
     * Speaks [text] with the chosen engine and emotional style. Returns true when the line was accepted;
     * [onStart] fires when audio actually begins and [onDone] exactly once when it ends or fails.
     */
    fun speak(
        settings: DjSpeechSettings,
        text: String,
        pitch: Float,
        rate: Float,
        preview: Boolean = false,
        onStart: () -> Unit,
        onDone: () -> Unit,
    ): Boolean {
        if (text.isBlank()) return false
        val my = ++token
        job?.cancel()
        job = null
        val oldDone = activeDone
        activeDone = null
        activeStart = null
        player.stop()
        android.stop()
        _phase.value = DjSpeakerPhase.IDLE
        _previewing.value = false
        oldDone?.invoke()

        _previewing.value = preview
        _lastError.value = null
        activeStart = onStart
        activeDone = onDone

        when {
            settings.engine == DjVoiceEngine.ANDROID ->
                startAndroid(my, settings, text, pitch, rate)
            else -> {
                val missing = settings.missingReason()
                if (missing != null) {
                    failOrFallback(my, settings, missing, text, pitch, rate)
                } else {
                    _phase.value = DjSpeakerPhase.SYNTHESIZING
                    val key = DjVoiceClient.cacheKey(settings, text)
                    val cached = cache.find(key)
                    if (cached != null) {
                        playAudio(my, settings, cached, text, pitch, rate)
                    } else {
                        job = scope.launch {
                            val result = client.synthesize(settings, text)
                            if (my != token) return@launch
                            val audio = result.getOrNull()
                            if (audio == null) {
                                failOrFallback(
                                    my, settings,
                                    result.exceptionOrNull()?.message ?: "Voice synthesis failed",
                                    text, pitch, rate,
                                )
                                return@launch
                            }
                            val file = runCatching { cache.put(key, audio) }.getOrNull()
                            if (file == null) {
                                failOrFallback(my, settings, "Could not store voice audio", text, pitch, rate)
                                return@launch
                            }
                            playAudio(my, settings, file, text, pitch, rate)
                        }
                    }
                }
            }
        }
        return true
    }

    private fun startAndroid(my: Int, settings: DjSpeechSettings, text: String, pitch: Float, rate: Float) {
        _activeLabel.value = AndroidTtsLabel
        _phase.value = DjSpeakerPhase.SYNTHESIZING
        val (styledPitch, styledRate) = androidDjPitchRate(settings, pitch, rate)
        val accepted = android.speak(
            text = text,
            pitch = styledPitch,
            rate = styledRate,
            onStart = { if (my == token) markStart(my) },
            onDone = { if (my == token) finish(my) },
        )
        if (!accepted && my == token) finish(my)
    }

    private fun failOrFallback(
        my: Int,
        settings: DjSpeechSettings,
        message: String,
        text: String,
        pitch: Float,
        rate: Float,
    ) {
        if (my != token) return
        _lastError.value = message
        if (!settings.fallbackToSystem) {
            finish(my)
            return
        }
        _activeLabel.value = AndroidFallbackLabel
        _phase.value = DjSpeakerPhase.SYNTHESIZING
        val (styledPitch, styledRate) = androidDjPitchRate(settings, pitch, rate)
        val accepted = android.speak(
            text = text,
            pitch = styledPitch,
            rate = styledRate,
            onStart = { if (my == token) markStart(my) },
            onDone = { if (my == token) finish(my) },
        )
        if (!accepted && my == token) finish(my)
    }

    private fun playAudio(
        my: Int,
        settings: DjSpeechSettings,
        file: File,
        text: String,
        pitch: Float,
        rate: Float,
    ) {
        _activeLabel.value = settings.displayLabel()
        _phase.value = DjSpeakerPhase.SYNTHESIZING
        player.play(
            file = file,
            onStart = { if (my == token) markStart(my) },
            onDone = { if (my == token) finish(my) },
            onError = { message ->
                if (my == token) {
                    runCatching { file.delete() }
                    failOrFallback(my, settings, message, text, pitch, rate)
                }
            },
        )
    }

    private fun markStart(my: Int) {
        if (my != token) return
        _phase.value = DjSpeakerPhase.SPEAKING
        val start = activeStart
        activeStart = null
        start?.invoke()
    }

    private fun finish(my: Int, error: String? = null) {
        if (my != token) return
        if (error != null) _lastError.value = error
        _phase.value = DjSpeakerPhase.IDLE
        _previewing.value = false
        activeStart = null
        val done = activeDone
        activeDone = null
        done?.invoke()
    }

    fun stop() {
        token++
        job?.cancel()
        job = null
        val done = activeDone
        activeDone = null
        activeStart = null
        player.stop()
        android.stop()
        _phase.value = DjSpeakerPhase.IDLE
        _previewing.value = false
        done?.invoke()
    }

    fun release() {
        stop()
        player.release()
        android.release()
        scope.cancel()
    }

    private companion object {
        const val AndroidTtsLabel = "Android TTS"
        const val AndroidFallbackLabel = "Android TTS (fallback)"
    }
}
