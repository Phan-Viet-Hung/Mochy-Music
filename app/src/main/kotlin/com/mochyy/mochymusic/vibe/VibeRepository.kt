// reads a short head of a song into a VibePoint, once per song, and keeps it on disk so the map opens instantly next time

package com.mochyy.mochymusic.vibe

import android.content.Context
import android.util.LruCache
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import com.mochyy.mochymusic.crossmix.StreamingTrackAnalyzer
import com.mochyy.mochymusic.playback.audio.StreamPcmDecoder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executors
import kotlin.math.roundToInt

@UnstableApi
class VibeRepository(
    private val context: Context,
    private val dataSourceFactory: () -> DataSource.Factory,
) {
    private val memory = LruCache<String, VibePoint>(256)
    private val cacheDir = File(context.cacheDir, "vibe-index-v1").also { it.mkdirs() }

    // one quiet worker: a scan must never compete with playback or the ui
    private val dispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            runnable.run()
        }, "vibe-index").apply { isDaemon = true }
    }.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    fun release() {
        scope.coroutineContext[Job]?.cancel()
        dispatcher.close()
        memory.evictAll()
    }

    fun trimMemory() {
        memory.trimToSize(32)
    }

    /** What is already known, without touching the stream. */
    fun cached(mediaId: String): VibePoint? = memory.get(mediaId) ?: read(mediaId)?.also { memory.put(mediaId, it) }

    fun cachedAll(mediaIds: List<String>): Map<String, VibePoint> {
        if (mediaIds.isEmpty()) return emptyMap()
        val out = HashMap<String, VibePoint>(mediaIds.size)
        for (id in mediaIds) {
            cached(id)?.let { out[id] = it }
        }
        return out
    }

    /**
     * Listens to the first [headMs] of the song. A cached result comes back immediately; a failed decode is not kept so an
     * expired stream url can work next time.
     */
    suspend fun analyze(item: MediaItem, headMs: Long = DefaultHeadMs): VibePoint? {
        val uri = item.localConfiguration?.uri ?: return null
        val mediaId = item.mediaId.ifBlank { uri.toString() }
        memory.get(mediaId)?.let { return it }
        withContext(Dispatchers.IO) {
            read(mediaId)
        }?.let {
            memory.put(mediaId, it)
            return it
        }
        return withContext(dispatcher) {
            val point = runCatching {
                withTimeoutOrNull(TimeoutMs) {
                    decode(uri, mediaId, headMs)
                }
            }.onFailure {
                android.util.Log.w("VibeIndex", "vibe read failed for $mediaId: ${it.message}")
            }.getOrNull() ?: return@withContext null
            memory.put(mediaId, point)
            write(mediaId, point)
            point
        }
    }

    private suspend fun decode(uri: android.net.Uri, mediaId: String, headMs: Long): VibePoint? {
        val analyzer = StreamingTrackAnalyzer()
        val resampler = MonoResampler()
        StreamPcmDecoder.decode(
            dataSourceFactory(),
            uri,
            mediaId,
            headMs.coerceIn(MinHeadMs, MaxHeadMs) * 1_000L,
        ) { pcm, channels, sampleRate, _ ->
            resampler.push(pcm, channels, sampleRate, analyzer)
        }
        val analysis = analyzer.finish(complete = false) ?: return null
        if (analysis.analyzedMs < MinAnalyzedMs) return null
        return VibePoint(
            energy = analysis.vibe.energy.coerceIn(0f, 1f),
            danceability = analysis.vibe.danceability.coerceIn(0f, 1f),
            brightness = analysis.vibe.brightness.coerceIn(0f, 1f),
            bassWeight = analysis.vibe.bassWeight.coerceIn(0f, 1f),
            minor = analysis.vibe.minor,
            bpm = analysis.bpm
                ?.takeIf { analysis.bpmConfidence >= 0.35f }
                ?.takeIf { it.isFinite() && it in 40f..240f }
                ?.roundToInt(),
            key = analysis.key?.takeIf { analysis.keyConfidence >= 0.3f },
            vocal = analysis.vocal.takeIf { it.isNotEmpty() }?.average()?.toFloat()?.coerceIn(0f, 1f),
            analyzedMs = analysis.analyzedMs,
        )
    }

    private fun read(mediaId: String): VibePoint? = runCatching {
        val file = cacheFile(mediaId)
        if (!file.exists()) return null
        DataInputStream(BufferedInputStream(file.inputStream())).use { input ->
            if (input.readInt() != CacheVersion) return null
            VibePoint(
                energy = input.readFloat().coerceIn(0f, 1f),
                danceability = input.readFloat().coerceIn(0f, 1f),
                brightness = input.readFloat().coerceIn(0f, 1f),
                bassWeight = input.readFloat().coerceIn(0f, 1f),
                minor = input.readBoolean(),
                bpm = input.readInt().takeIf { it > 0 },
                key = input.readUTF().ifBlank { null },
                vocal = input.readFloat().takeIf { it >= 0f },
                analyzedMs = input.readLong(),
            )
        }
    }.getOrNull()

    private fun write(mediaId: String, point: VibePoint) = runCatching {
        val target = cacheFile(mediaId)
        val temp = File(target.parentFile, target.name + ".tmp")
        DataOutputStream(BufferedOutputStream(temp.outputStream())).use { out ->
            out.writeInt(CacheVersion)
            out.writeFloat(point.energy)
            out.writeFloat(point.danceability)
            out.writeFloat(point.brightness)
            out.writeFloat(point.bassWeight)
            out.writeBoolean(point.minor)
            out.writeInt(point.bpm ?: -1)
            out.writeUTF(point.key.orEmpty())
            out.writeFloat(point.vocal ?: -1f)
            out.writeLong(point.analyzedMs)
        }
        // written whole then swapped in, so a crash mid-write can't leave a half file to misread
        temp.renameTo(target)
        prune()
    }

    private fun prune() {
        val files = cacheDir.listFiles { file -> file.isFile && !file.name.endsWith(".tmp") } ?: return
        if (files.size <= PruneAbove) return
        files.sortBy { it.lastModified() }
        for (i in 0 until files.size - PruneTo) {
            files[i].delete()
        }
    }

    private fun cacheFile(mediaId: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(mediaId.toByteArray())
        val hex = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val value = digest[i].toInt() and 0xFF
            hex[i * 2] = HexChars[value ushr 4]
            hex[i * 2 + 1] = HexChars[value and 0x0F]
        }
        return File(cacheDir, String(hex))
    }

    private companion object {
        const val CacheVersion = 1
        const val DefaultHeadMs = 22_000L
        const val MinHeadMs = 10_000L
        const val MaxHeadMs = 45_000L
        const val MinAnalyzedMs = 8_000L
        const val TimeoutMs = 45_000L
        const val PruneAbove = 2_000
        const val PruneTo = 1_800
        val HexChars = "0123456789abcdef".toCharArray()
    }
}

/** downmixes pcm 16 to mono and resamples it to the analyser's rate, carrying phase between calls */
private class MonoResampler {
    private val out = FloatArray(8_192)
    private var samples = ShortArray(0)
    private var count = 0
    private var position = 0.0
    private var previous = 0f

    fun push(pcm: java.nio.ShortBuffer, channels: Int, inputRate: Int, analyzer: StreamingTrackAnalyzer) {
        val step = inputRate.toDouble() / StreamingTrackAnalyzer.SampleRate
        val frames = pcm.remaining() / channels
        val total = frames * channels
        if (total <= 0) return
        if (samples.size < total) samples = ShortArray(total)
        pcm.get(samples, 0, total)
        val invScale = 1f / (32_768f * channels)
        var idx = 0
        for (frame in 0 until frames) {
            var sum = 0
            for (c in 0 until channels) sum += samples[idx++]
            val current = sum * invScale
            // emit every output sample that falls between the previous input sample and this one
            while (position <= 1.0) {
                out[count++] = previous + (current - previous) * position.toFloat()
                if (count == out.size) {
                    analyzer.feed(out, count)
                    count = 0
                }
                position += step
            }
            position -= 1.0
            previous = current
        }
        if (count > 0) {
            analyzer.feed(out, count)
            count = 0
        }
    }
}
