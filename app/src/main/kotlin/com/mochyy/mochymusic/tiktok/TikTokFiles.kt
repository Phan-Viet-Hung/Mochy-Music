package com.mochyy.mochymusic.tiktok

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.mochyy.mochymusic.db.MusicDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDateTime

/**
 * TikTok imports live in app-private storage, so uninstalling Mochy loses the files.
 * These helpers put copies somewhere a person can reach: Music/TikTok on the card,
 * and a json of the source links in Download for a one-tap re-import later.
 */
object TikTokFiles {
    data class ExportResult(val exported: Int, val failed: Int, val location: String)

    suspend fun exportAll(context: Context, database: MusicDatabase): ExportResult =
        withContext(Dispatchers.IO) {
            val songs = runCatching {
                database.playlistSongs(TikTokImporter.TIKTOK_PLAYLIST_ID).first()
            }.getOrDefault(emptyList())

            var exported = 0
            var failed = 0
            var location = "Music/TikTok"
            for (entry in songs) {
                val localUri = entry.song.song.localUri ?: continue
                val source = File(Uri.parse(localUri).path ?: continue)
                if (!source.exists() || source.length() == 0L) {
                    failed++
                    continue
                }
                val written = runCatching { writeAudio(context, source) }.getOrNull()
                if (written != null) {
                    exported++
                    location = written.substringBeforeLast('/')
                } else {
                    failed++
                }
            }
            ExportResult(exported, failed, location)
        }

    private fun writeAudio(context: Context, source: File): String? {
        val musicDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "TikTok")
        if (musicDir.exists() || musicDir.mkdirs()) {
            val dest = uniqueFile(musicDir, source.name)
            if (runCatching { source.copyTo(dest, overwrite = false) }.isSuccess) {
                return dest.absolutePath
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val mime = mimeOf(source.extension)
            val collection = if (mime.startsWith("video/")) {
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            } else {
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, source.name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_MUSIC}/TikTok")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(collection, values) ?: return null
            val written = runCatching {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    source.inputStream().use { it.copyTo(out) }
                } != null
            }.getOrDefault(false)
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            runCatching { context.contentResolver.update(uri, values, null, null) }
            if (!written) {
                runCatching { context.contentResolver.delete(uri, null, null) }
                return null
            }
            return "${Environment.DIRECTORY_MUSIC}/TikTok/${source.name}"
        }
        val fallbackDir = File(context.getExternalFilesDir(Environment.DIRECTORY_MUSIC), "TikTok").apply { mkdirs() }
        val dest = uniqueFile(fallbackDir, source.name)
        return runCatching { source.copyTo(dest, overwrite = false) }
            .map { dest.absolutePath }
            .getOrNull()
    }

    /** a json of every imported link that still has a song, so a reinstall can bring them back */
    suspend fun backupLinks(
        context: Context,
        database: MusicDatabase,
        name: String = "mochy-tiktok-links-${System.currentTimeMillis()}.json",
    ): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                val prefs = context.getSharedPreferences("tiktok_import", Context.MODE_PRIVATE)
                val items = JSONArray()
                prefs.all.keys
                    .filter { it.startsWith("url_") }
                    .map { it.removePrefix("url_") }
                    .sorted()
                    .forEach { songId ->
                        val url = prefs.getString("url_$songId", null) ?: return@forEach
                        val song = database.song(songId).first()?.song
                        items.put(
                            JSONObject().apply {
                                put("songId", songId)
                                put("title", song?.title.orEmpty())
                                put("url", url)
                            },
                        )
                    }
                val root = JSONObject().apply {
                    put("kind", "mochy-tiktok-imports")
                    put("exportedAt", LocalDateTime.now().toString())
                    put("count", items.length())
                    put("items", items)
                }
                writeDownload(context, name, root.toString(2))
            }
        }

    /** the links out of a backup file, ready to hand back to the importer */
    fun linksFromBackup(json: String): List<String> = runCatching {
        val items = JSONObject(json).optJSONArray("items") ?: return emptyList()
        buildList {
            for (index in 0 until items.length()) {
                items.optJSONObject(index)
                    ?.optString("url")
                    ?.takeIf { it.isNotBlank() }
                    ?.let(::add)
            }
        }
    }.getOrDefault(emptyList())

    private fun writeDownload(context: Context, name: String, text: String): String {
        val direct = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), name)
        if (runCatching { direct.writeText(text) }.isSuccess) return direct.absolutePath
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/json")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
            val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                val written = runCatching {
                    context.contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray()) }
                }.isSuccess
                if (written) return "${Environment.DIRECTORY_DOWNLOADS}/$name"
            }
        }
        val fallback = File(context.getExternalFilesDir(null), name)
        fallback.writeText(text)
        return fallback.absolutePath
    }

    private fun uniqueFile(dir: File, name: String): File {
        var candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val base = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "")
        var index = 1
        while (candidate.exists()) {
            candidate = File(dir, if (ext.isEmpty()) "$base ($index)" else "$base ($index).$ext")
            index++
        }
        return candidate
    }

    private fun mimeOf(extension: String): String = when (extension.lowercase()) {
        "mp3" -> "audio/mpeg"
        "m4a", "aac" -> "audio/mp4"
        "flac" -> "audio/flac"
        "wav" -> "audio/wav"
        "ogg", "opus" -> "audio/ogg"
        "mp4" -> "video/mp4"
        "webm" -> "video/webm"
        else -> "audio/*"
    }
}
