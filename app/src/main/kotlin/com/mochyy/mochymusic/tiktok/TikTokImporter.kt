package com.mochyy.mochymusic.tiktok

import android.content.Context
import android.net.Uri
import com.mochyy.mochymusic.db.MusicDatabase
import com.mochyy.mochymusic.db.entities.ArtistEntity
import com.mochyy.mochymusic.db.entities.PlaylistEntity
import com.mochyy.mochymusic.db.entities.PlaylistSongMap
import com.mochyy.mochymusic.db.entities.SongArtistMap
import com.mochyy.mochymusic.db.entities.SongEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException
import java.time.LocalDateTime
import java.util.UUID

object TikTokImporter {
    const val TIKTOK_PLAYLIST_ID = "LP_TIKTOK"
    const val TIKTOK_PLAYLIST_NAME = "TikTok"

    private val UrlRegex = Regex("""https?://[^\s<>"]+""", RegexOption.IGNORE_CASE)
    private const val TikWmBase = "https://www.tikwm.com"
    private const val PrefsName = "tiktok_import"
    private const val KeyAudioOnly = "audio_only"
    private const val DirName = "tiktok"

    /** files this young are left alone: a download may still be writing them */
    private const val OrphanGraceMs = 10 * 60 * 1000L

    enum class Status { ADDED, EXISTS, FAILED }

    data class ItemResult(
        val url: String,
        val status: Status,
        val songId: String? = null,
        val title: String? = null,
        val error: String? = null,
    )

    data class BatchResult(val items: List<ItemResult>) {
        val added get() = items.count { it.status == Status.ADDED }
        val existing get() = items.count { it.status == Status.EXISTS }
        val failed get() = items.count { it.status == Status.FAILED }
        val firstFailure get() = items.firstOrNull { it.status == Status.FAILED }
    }

    fun extractTikTokUrls(rawText: String?): List<String> {
        if (rawText.isNullOrBlank()) return emptyList()
        return UrlRegex.findAll(rawText)
            .map { it.value.trimEnd('.', ',', ')', ']', '"', '\'') }
            .filter { url ->
                val host = runCatching { Uri.parse(url).host.orEmpty().lowercase() }.getOrDefault("")
                host == "tiktok.com" || host.endsWith(".tiktok.com")
            }
            .distinct()
            .toList()
    }

    fun extractTikTokUrl(rawText: String?): String? = extractTikTokUrls(rawText).firstOrNull()

    fun isTikTokPlaylist(playlistId: String?, playlistName: String?): Boolean =
        playlistId == TIKTOK_PLAYLIST_ID || playlistName.equals(TIKTOK_PLAYLIST_NAME, ignoreCase = true)

    /** the import remembers whether the user last asked for audio only */
    fun isAudioOnlyDefault(context: Context): Boolean =
        context.getSharedPreferences(PrefsName, Context.MODE_PRIVATE).getBoolean(KeyAudioOnly, false)

    fun setAudioOnlyDefault(context: Context, value: Boolean) {
        context.getSharedPreferences(PrefsName, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KeyAudioOnly, value)
            .apply()
    }

    /** the source link is kept so the list can be exported and re-imported after a reinstall */
    private fun rememberSourceUrl(context: Context, songId: String, url: String) {
        context.getSharedPreferences(PrefsName, Context.MODE_PRIVATE)
            .edit()
            .putString("url_$songId", url)
            .apply()
    }

    /** what happened, said the way a person would */
    fun summary(result: BatchResult): String {
        val single = result.items.singleOrNull()
        if (single != null) {
            return when (single.status) {
                Status.ADDED -> "Đã thêm vào TikTok: ${single.title.orEmpty()}"
                Status.EXISTS -> "Bài này đã có trong TikTok: ${single.title.orEmpty()}"
                Status.FAILED -> "Lỗi tải TikTok: ${single.error ?: "Không xác định"}"
            }
        }
        val parts = mutableListOf<String>()
        if (result.added > 0) parts += "Đã thêm ${result.added} bài"
        if (result.existing > 0) parts += "${result.existing} bài đã có"
        if (result.failed > 0) parts += "${result.failed} bài lỗi"
        val head = parts.joinToString(", ").ifBlank { "Không có gì để nhập" }
        val reason = result.firstFailure?.error
        return if (reason != null && result.failed == 1) "$head: $reason" else head
    }

    fun errorText(error: Throwable): String = when (error) {
        is UnknownHostException, is ConnectException, is SocketTimeoutException -> "Không có kết nối mạng"
        is IllegalArgumentException, is IllegalStateException ->
            error.message?.takeIf { it.isNotBlank() } ?: "Lỗi không xác định"
        else -> error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
    }

    /** single-link import kept for callers that only need one result */
    suspend fun importFromTikTok(
        context: Context,
        database: MusicDatabase,
        rawInput: String,
        targetPlaylistId: String? = null,
        audioOnly: Boolean = isAudioOnlyDefault(context),
        forceRedownload: Boolean = false,
    ): Result<String> {
        val result = importBatch(context, database, rawInput, targetPlaylistId, audioOnly, forceRedownload)
        val item = result.items.firstOrNull()
            ?: return Result.failure(IllegalArgumentException("Không tìm thấy link TikTok hợp lệ"))
        return if (item.status == Status.FAILED) {
            Result.failure(IllegalStateException(item.error ?: "Tải video TikTok thất bại"))
        } else {
            Result.success(item.title.orEmpty())
        }
    }

    /**
     * Every TikTok link found in [rawInput] is imported in turn. Files, songs and the
     * playlist row are written one link at a time so a bad link never sinks the batch.
     */
    suspend fun importBatch(
        context: Context,
        database: MusicDatabase,
        rawInput: String,
        targetPlaylistId: String? = null,
        audioOnly: Boolean = isAudioOnlyDefault(context),
        forceRedownload: Boolean = false,
        onProgress: ((done: Int, total: Int, url: String) -> Unit)? = null,
    ): BatchResult = withContext(Dispatchers.IO) {
        val urls = extractTikTokUrls(rawInput)
        if (urls.isEmpty()) {
            return@withContext BatchResult(
                listOf(
                    ItemResult(
                        url = rawInput.take(160),
                        status = Status.FAILED,
                        error = "Không tìm thấy link TikTok hợp lệ",
                    ),
                ),
            )
        }

        val results = ArrayList<ItemResult>(urls.size)
        urls.forEachIndexed { index, url ->
            onProgress?.invoke(index + 1, urls.size, url)
            TikTokImportNotifier.progress(context, index, urls.size)
            val item = try {
                importSingle(context, database, url, targetPlaylistId, audioOnly, forceRedownload)
            } catch (t: Throwable) {
                ItemResult(url, Status.FAILED, error = errorText(t))
            }
            results += item
        }

        val batch = BatchResult(results)
        runCatching { cleanupOrphanFiles(context, database) }
        // keep one small json of the links up to date, so a reinstall can re-import them
        runCatching { TikTokFiles.backupLinks(context, database, "mochy-tiktok-links.json") }
        TikTokImportNotifier.finished(context, batch)
        batch
    }

    private suspend fun importSingle(
        context: Context,
        database: MusicDatabase,
        url: String,
        targetPlaylistId: String?,
        audioOnly: Boolean,
        forceRedownload: Boolean,
    ): ItemResult {
        val metadata = fetchTikTokMetadata(url)
        val songId = "TIKTOK_${metadata.videoId}"
        val existing = database.song(songId).first()?.song

        // already here: tell the caller instead of downloading the same video again
        if (existing != null && !forceRedownload) {
            rememberSourceUrl(context, songId, url)
            val destPlaylistId = ensureTikTokPlaylist(database, targetPlaylistId, null)
            val linked = linkIfMissing(database, songId, destPlaylistId)
            return ItemResult(
                url = url,
                status = if (linked) Status.ADDED else Status.EXISTS,
                songId = songId,
                title = existing.title,
            )
        }

        val dir = File(context.filesDir, DirName).apply { mkdirs() }
        val audioFile = audioOnly && metadata.audioUrl != null
        val extension = if (audioFile) "mp3" else "mp4"
        val mediaFile = File(dir, "${metadata.videoId}.$extension")
        if (!mediaFile.exists() || mediaFile.length() == 0L) {
            downloadToFile(if (audioFile) metadata.audioUrl!! else metadata.playUrl, mediaFile)
        }
        if (!mediaFile.exists() || mediaFile.length() == 0L) {
            throw IllegalStateException(
                if (audioFile) "Tải âm thanh TikTok thất bại" else "Tải video TikTok thất bại",
            )
        }

        val thumbnailUri = metadata.coverUrl?.let { cover ->
            val coverFile = File(dir, "${metadata.videoId}.jpg")
            if (!coverFile.exists() || coverFile.length() == 0L) {
                runCatching { downloadToFile(cover, coverFile) }
            }
            if (coverFile.exists() && coverFile.length() > 0L) {
                Uri.fromFile(coverFile).toString()
            } else {
                cover
            }
        }

        val duration = when {
            audioFile && metadata.audioDurationSeconds > 0 -> metadata.audioDurationSeconds
            else -> metadata.durationSeconds
        }
        val localUri = Uri.fromFile(mediaFile).toString()

        database.withTransaction {
            val now = LocalDateTime.now()
            if (existing == null) {
                insert(
                    SongEntity(
                        id = songId,
                        title = metadata.title,
                        duration = duration,
                        thumbnailUrl = thumbnailUri,
                        isLocal = true,
                        inLibrary = now,
                        localUri = localUri,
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
            } else {
                // a re-download keeps the song's place and play counts, only the file moves
                update(
                    existing.copy(
                        title = metadata.title,
                        duration = duration,
                        thumbnailUrl = thumbnailUri ?: existing.thumbnailUrl,
                        localUri = localUri,
                        dateModified = now,
                    ),
                )
            }

            val destPlaylistId = ensureTikTokPlaylist(database, targetPlaylistId, thumbnailUri)
            linkIfMissing(database, songId, destPlaylistId)
        }

        rememberSourceUrl(context, songId, url)
        return ItemResult(
            url = url,
            status = Status.ADDED,
            songId = songId,
            title = metadata.title,
        )
    }

    /** opens the TikTok playlist for callers that need it to exist before the first import */
    suspend fun ensurePlaylist(database: MusicDatabase): String = withContext(Dispatchers.IO) {
        ensureTikTokPlaylist(database, null, null)
    }

    /** puts the empty TikTok playlist in the library once, so the import screen is reachable before any song exists */
    suspend fun seedPlaylistOnce(context: Context, database: MusicDatabase) {
        val prefs = context.getSharedPreferences(PrefsName, Context.MODE_PRIVATE)
        // v2: the first seed made the playlist but left it un-bookmarked, so the library list hid it; run once more
        // for anyone who already went through that
        if (prefs.getBoolean("playlist_seeded_v2", false)) return
        ensurePlaylist(database)
        prefs.edit().putBoolean("playlist_seeded_v2", true).apply()
    }

    /** the TikTok playlist is made on the first import and its cover follows the newest song */
    private fun ensureTikTokPlaylist(
        database: MusicDatabase,
        targetPlaylistId: String?,
        thumbnailUri: String?,
    ): String {
        if (targetPlaylistId != null && database.playlistEntity(targetPlaylistId) != null) {
            return targetPlaylistId
        }
        val existing = database.playlistEntity(TIKTOK_PLAYLIST_ID)
        if (existing == null) {
            database.insert(
                PlaylistEntity(
                    id = TIKTOK_PLAYLIST_ID,
                    name = TIKTOK_PLAYLIST_NAME,
                    thumbnailUrl = thumbnailUri,
                    // the library's playlist list only reads bookmarked rows, an un-bookmarked TikTok playlist is
                    // invisible no matter how it was created
                    bookmarkedAt = LocalDateTime.now(),
                    isLocal = true,
                    isEditable = true,
                    createdAt = LocalDateTime.now(),
                    lastUpdateTime = LocalDateTime.now(),
                ),
            )
        } else if (existing.bookmarkedAt == null || (thumbnailUri != null && existing.thumbnailUrl != thumbnailUri)) {
            database.update(
                existing.copy(
                    thumbnailUrl = thumbnailUri ?: existing.thumbnailUrl,
                    bookmarkedAt = existing.bookmarkedAt ?: LocalDateTime.now(),
                    lastUpdateTime = LocalDateTime.now(),
                ),
            )
        }
        return TIKTOK_PLAYLIST_ID
    }

    /** true when the song needed adding to the playlist */
    private fun linkIfMissing(database: MusicDatabase, songId: String, playlistId: String): Boolean {
        val alreadyInPlaylist = database.playlistSongMaps(songId).any { it.playlistId == playlistId }
        if (alreadyInPlaylist) return false
        database.shiftPlaylistPositions(playlistId, 1)
        database.insert(
            PlaylistSongMap(
                songId = songId,
                playlistId = playlistId,
                position = 0,
            ),
        )
        return true
    }

    /**
     * Deletes downloaded files no song points at any more, which is what leaves
     * `filesDir/tiktok` growing forever once songs are removed from the library.
     */
    suspend fun cleanupOrphanFiles(context: Context, database: MusicDatabase) = withContext(Dispatchers.IO) {
        val dir = File(context.filesDir, DirName)
        val files = dir.listFiles() ?: return@withContext
        val cutoff = System.currentTimeMillis() - OrphanGraceMs
        for (file in files) {
            if (!file.isFile || file.lastModified() > cutoff) continue
            if (file.name.endsWith(".part")) {
                file.delete()
                continue
            }
            val base = file.name.substringBeforeLast('.')
            val song = database.song("TIKTOK_$base").first()?.song
            val referenced = song != null &&
                (
                    song.localUri?.endsWith("/${file.name}") == true ||
                        song.thumbnailUrl?.endsWith("/${file.name}") == true
                    )
            if (!referenced) file.delete()
        }
    }

    private data class TikTokVideoMetadata(
        val videoId: String,
        val title: String,
        val authorName: String,
        val durationSeconds: Int,
        val playUrl: String,
        val coverUrl: String?,
        val audioUrl: String? = null,
        val audioDurationSeconds: Int = -1,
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
        val musicInfo = data.optJSONObject("music_info")
        val audioUrl = data.optString("music").takeIf { it.isNotBlank() }?.let(::absolutizeTikWmUrl)
            ?: musicInfo?.optString("play")?.takeIf { it.isNotBlank() }?.let(::absolutizeTikWmUrl)
        val author = data.optJSONObject("author")
        val authorName = author?.optString("nickname")?.ifBlank { author.optString("unique_id") }
            ?.takeIf { it.isNotBlank() } ?: "TikTok"
        val title = data.optString("title").trim()
            .replace(Regex("""\s+"""), " ")
            .take(120)
            .ifBlank { "TikTok Video $videoId" }
        val duration = data.optInt("duration", -1)
        val audioDuration = musicInfo?.optInt("duration", -1) ?: -1

        return TikTokVideoMetadata(
            videoId = videoId,
            title = title,
            authorName = authorName,
            durationSeconds = duration,
            playUrl = playUrl,
            coverUrl = coverUrl,
            audioUrl = audioUrl,
            audioDurationSeconds = audioDuration,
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
