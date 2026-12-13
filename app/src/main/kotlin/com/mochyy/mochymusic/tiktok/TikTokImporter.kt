package com.mochyy.mochymusic.tiktok

import android.content.Context
import android.net.Uri
import com.mochyy.mochymusic.db.MusicDatabase
import com.mochyy.mochymusic.db.entities.ArtistEntity
import com.mochyy.mochymusic.db.entities.PlaylistEntity
import com.mochyy.mochymusic.db.entities.PlaylistSongMap
import com.mochyy.mochymusic.db.entities.SongArtistMap
import com.mochyy.mochymusic.db.entities.SongEntity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.LocalDateTime
import java.util.UUID

object TikTokImporter {
    const val TIKTOK_PLAYLIST_ID = "LP_TIKTOK"
    const val TIKTOK_PLAYLIST_NAME = "TikTok"

    private val UrlRegex = Regex("""https?://[^\s<>"]+""", RegexOption.IGNORE_CASE)
    private const val TikWmBase = "https://www.tikwm.com"

    fun extractTikTokUrl(rawText: String?): String? {
        if (rawText.isNullOrBlank()) return null
        return UrlRegex.findAll(rawText)
            .map { it.value.trimEnd('.', ',', ')', ']', '"', '\'') }
            .firstOrNull { url ->
                val host = runCatching { Uri.parse(url).host.orEmpty().lowercase() }.getOrDefault("")
                host == "tiktok.com" || host.endsWith(".tiktok.com")
            }
    }

    fun isTikTokPlaylist(playlistId: String?, playlistName: String?): Boolean =
        playlistId == TIKTOK_PLAYLIST_ID || playlistName.equals(TIKTOK_PLAYLIST_NAME, ignoreCase = true)

    suspend fun importFromTikTok(
        context: Context,
        database: MusicDatabase,
        rawInput: String,
        targetPlaylistId: String? = null,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val tiktokUrl = extractTikTokUrl(rawInput)
                ?: throw IllegalArgumentException("Không tìm thấy link TikTok hợp lệ")

            val metadata = fetchTikTokMetadata(tiktokUrl)

            val tikTokDir = File(context.filesDir, "tiktok").apply { mkdirs() }
            val videoFile = File(tikTokDir, "${metadata.videoId}.mp4")
            if (!videoFile.exists() || videoFile.length() == 0L) {
                downloadToFile(metadata.playUrl, videoFile)
            }
            if (!videoFile.exists() || videoFile.length() == 0L) {
                throw IllegalStateException("Tải video TikTok thất bại")
            }

            val thumbnailUri = metadata.coverUrl?.let { cover ->
                val coverFile = File(tikTokDir, "${metadata.videoId}.jpg")
                if (!coverFile.exists() || coverFile.length() == 0L) {
                    runCatching { downloadToFile(cover, coverFile) }
                }
                if (coverFile.exists() && coverFile.length() > 0L) {
                    Uri.fromFile(coverFile).toString()
                } else {
                    cover
                }
            }

            val songId = "TIKTOK_${metadata.videoId}"
            val existingSong = database.song(songId).first()
            val txDone = CompletableDeferred<Unit>()

            database.transaction {
                try {
                    if (existingSong == null) {
                        insert(
                            SongEntity(
                                id = songId,
                                title = metadata.title,
                                duration = metadata.durationSeconds,
                                thumbnailUrl = thumbnailUri,
                                isLocal = true,
                                inLibrary = LocalDateTime.now(),
                                localUri = Uri.fromFile(videoFile).toString(),
                            ),
                        )

                        val artistId = artistByName(metadata.authorName)?.id
                            ?: ArtistEntity.generateArtistId().also { newArtistId ->
                                insert(
                                    ArtistEntity(
                                        id = newArtistId,
                                        name = metadata.authorName,
                                        isLocal = true,
                                    ),
                                )
                            }
                        insert(
                            SongArtistMap(
                                songId = songId,
                                artistId = artistId,
                                position = 0,
                            ),
                        )
                    }

                    val destPlaylistId = if (targetPlaylistId != null && playlistEntity(targetPlaylistId) != null) {
                        targetPlaylistId
                    } else {
                        if (playlistEntity(TIKTOK_PLAYLIST_ID) == null) {
                            insert(
                                PlaylistEntity(
                                    id = TIKTOK_PLAYLIST_ID,
                                    name = TIKTOK_PLAYLIST_NAME,
                                    thumbnailUrl = thumbnailUri,
                                    isLocal = true,
                                    isEditable = true,
                                    createdAt = LocalDateTime.now(),
                                    lastUpdateTime = LocalDateTime.now(),
                                ),
                            )
                        }
                        TIKTOK_PLAYLIST_ID
                    }

                    val alreadyInPlaylist = playlistSongMaps(songId).any { it.playlistId == destPlaylistId }
                    if (!alreadyInPlaylist) {
                        shiftPlaylistPositions(destPlaylistId, 1)
                        insert(
                            PlaylistSongMap(
                                songId = songId,
                                playlistId = destPlaylistId,
                                position = 0,
                            ),
                        )
                    }

                    txDone.complete(Unit)
                } catch (t: Throwable) {
                    txDone.completeExceptionally(t)
                }
            }

            txDone.await()
            metadata.title
        }
    }

    private data class TikTokVideoMetadata(
        val videoId: String,
        val title: String,
        val authorName: String,
        val durationSeconds: Int,
        val playUrl: String,
        val coverUrl: String?,
    )

    private fun fetchTikTokMetadata(tiktokUrl: String): TikTokVideoMetadata {
        val encoded = URLEncoder.encode(tiktokUrl, "UTF-8")
        val apiUrl = "$TikWmBase/api/?url=$encoded"
        val conn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 20_000
            setRequestProperty("User-Agent", "mochy-android")
            setRequestProperty("Accept", "application/json")
        }
        val body = try {
            val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
            stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        } finally {
            conn.disconnect()
        }

        val root = JSONObject(body)
        if (root.optInt("code", -1) != 0) {
            val msg = root.optString("msg").ifBlank { "Không thể phân tích link TikTok" }
            throw IllegalStateException(msg)
        }

        val data = root.optJSONObject("data")
            ?: throw IllegalStateException("Không có dữ liệu video TikTok")

        val videoId = data.optString("id").ifBlank { UUID.randomUUID().toString() }
        val rawPlay = data.optString("play").ifBlank { data.optString("wmplay") }
        if (rawPlay.isBlank()) {
            throw IllegalStateException("Link này không chứa video MP4 (có thể là bài đăng ảnh)")
        }

        val playUrl = absolutizeTikWmUrl(rawPlay)
        val rawCover = data.optString("cover").ifBlank { data.optString("origin_cover") }
        val coverUrl = rawCover.takeIf { it.isNotBlank() }?.let(::absolutizeTikWmUrl)
        val author = data.optJSONObject("author")
        val authorName = author?.optString("nickname")?.ifBlank { author.optString("unique_id") }
            ?.takeIf { it.isNotBlank() } ?: "TikTok"
        val title = data.optString("title").trim()
            .replace(Regex("""\s+"""), " ")
            .take(120)
            .ifBlank { "TikTok Video $videoId" }
        val duration = data.optInt("duration", -1)

        return TikTokVideoMetadata(
            videoId = videoId,
            title = title,
            authorName = authorName,
            durationSeconds = duration,
            playUrl = playUrl,
            coverUrl = coverUrl,
        )
    }

    private fun absolutizeTikWmUrl(url: String): String =
        if (url.startsWith("/")) "$TikWmBase$url" else url

    private fun downloadToFile(fileUrl: String, dest: File) {
        val tempFile = File(dest.parentFile, "${dest.name}.part")
        val conn = (URL(fileUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "mochy-android")
        }
        try {
            if (conn.responseCode !in 200..299) {
                throw IllegalStateException("HTTP ${conn.responseCode} khi tải file")
            }
            conn.inputStream.use { input ->
                tempFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            if (dest.exists()) dest.delete()
            if (!tempFile.renameTo(dest)) {
                tempFile.copyTo(dest, overwrite = true)
                tempFile.delete()
            }
        } catch (t: Throwable) {
            tempFile.delete()
            throw t
        } finally {
            conn.disconnect()
        }
    }
}
