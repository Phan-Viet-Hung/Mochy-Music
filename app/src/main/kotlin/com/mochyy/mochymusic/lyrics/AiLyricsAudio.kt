// AiLyricsAudio.kt

package com.mochyy.mochymusic.lyrics

import android.net.Uri
import androidx.core.net.toUri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import com.mochyy.mochymusic.models.MediaMetadata
import com.mochyy.mochymusic.playback.audio.StreamPcmDecoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Turns a song into short wav slices the speech-to-text model can hear.
 *
 * The player's own data source is reused, so a youtube id, a cached stream and a local file all work, and the audio is
 * mixed down to 16 khz mono which is what whisper style models want anyway. Slices carry a little overlap at their end
 * so a word on a boundary is not cut in half; the transcriber skips the repeated head of the next slice.
 */
@UnstableApi
object AiLyricsAudio {
    class Chunk(val file: File, val startMs: Long, val endMs: Long)

    @Volatile private var factory: (() -> DataSource.Factory)? = null
    @Volatile private var resolver: ((id: String, localUri: String?) -> Pair<Uri, String>?)? = null

    fun install(
        factory: () -> DataSource.Factory,
        resolver: (id: String, localUri: String?) -> Pair<Uri, String>?,
    ) {
        this.factory = factory
        this.resolver = resolver
    }

    fun isReady(): Boolean = factory != null

    suspend fun chunks(
        mediaMetadata: MediaMetadata,
        output: File,
        onProgress: ((Float) -> Unit)? = null,
    ): List<Chunk> = withContext(Dispatchers.IO) {
        val source = factory?.invoke() ?: return@withContext emptyList()
        val (uri, key) = resolver?.invoke(mediaMetadata.id, mediaMetadata.localUri)
            ?: (mediaMetadata.localUri?.takeIf { it.isNotBlank() }?.toUri() ?: mediaMetadata.id.toUri()) to mediaMetadata.id
        output.mkdirs()
        output.listFiles()?.forEach { it.delete() }

        val chunkSamples = (ChunkMs * Rate / 1_000).toInt()
        val overlapSamples = (OverlapMs * Rate / 1_000).toInt()
        val buffer = ShortArray(chunkSamples + overlapSamples)
        val chunks = ArrayList<Chunk>()
        var filled = 0
        var chunkStart = 0L
        var total = 0L
        var durationSamples = 0L
        var index = 0
        var resampler: StereoResampler? = null
        var lastReported = -1

        fun flush(final: Boolean) {
            if (filled < Rate / 2) return
            val startMs = chunkStart * 1_000 / Rate
            val endMs = startMs + filled * 1_000L / Rate
            val file = File(output, "part-${index++}.wav")
            writeWav(file, buffer, filled)
            chunks += Chunk(file, startMs, endMs)
            chunkStart += chunkSamples
            val keep = if (final) 0 else min(overlapSamples, filled)
            if (keep > 0) buffer.copyInto(buffer, 0, filled - keep, filled)
            filled = keep
        }

        StreamPcmDecoder.decode(
            factory = source,
            uri = uri,
            key = key,
            limitUs = MaxSongUs,
            onDuration = { durationUs ->
                if (durationUs > 0) durationSamples = durationUs * Rate / 1_000_000L
            },
        ) { pcm, channels, sampleRate, _ ->
            val resample = resampler?.takeIf { it.inputRate == sampleRate } ?: StereoResampler(sampleRate, Rate).also { resampler = it }
            resample.push(pcm, channels) { mid, _ ->
                buffer[filled++] = (mid * 32_767f).roundToInt().coerceIn(-32_768, 32_767).toShort()
                total++
                if (filled == buffer.size) flush(false)
                if (durationSamples > 0) {
                    val percent = (total * 100 / durationSamples).toInt().coerceIn(0, 100)
                    if (percent != lastReported) {
                        lastReported = percent
                        onProgress?.invoke(percent / 100f)
                    }
                }
            }
        }
        flush(true)
        chunks
    }

    private fun writeWav(file: File, samples: ShortArray, count: Int, rate: Int = Rate) {
        val dataBytes = count * 2
        val data = ByteArray(dataBytes)
        for (i in 0 until count) {
            val value = samples[i].toInt()
            data[i * 2] = (value and 0xFF).toByte()
            data[i * 2 + 1] = ((value shr 8) and 0xFF).toByte()
        }
        BufferedOutputStream(FileOutputStream(file)).use { out ->
            out.writeAscii("RIFF")
            out.writeIntLe(36 + dataBytes)
            out.writeAscii("WAVE")
            out.writeAscii("fmt ")
            out.writeIntLe(16)
            out.writeShortLe(1)
            out.writeShortLe(1)
            out.writeIntLe(rate)
            out.writeIntLe(rate * 2)
            out.writeShortLe(2)
            out.writeShortLe(16)
            out.writeAscii("data")
            out.writeIntLe(dataBytes)
            out.write(data)
            out.flush()
        }
    }

    private fun OutputStream.writeAscii(text: String) = write(text.toByteArray(Charsets.US_ASCII))

    private fun OutputStream.writeShortLe(value: Int) {
        write(value and 0xFF)
        write((value shr 8) and 0xFF)
    }

    private fun OutputStream.writeIntLe(value: Int) {
        writeShortLe(value and 0xFFFF)
        writeShortLe((value ushr 16) and 0xFFFF)
    }

    /** Longest stretch sent for one song; past this the lyrics are still written for what was heard. */
    private const val MaxSongUs = 45 * 60 * 1_000_000L
    private const val Rate = 16_000
    // thirty seconds is whisper's own window, so a language change inside a mashup is detected per window instead of
    // being dragged to the language of a whole minute
    private const val ChunkMs = 30_000
    private const val OverlapMs = 2_000
}
