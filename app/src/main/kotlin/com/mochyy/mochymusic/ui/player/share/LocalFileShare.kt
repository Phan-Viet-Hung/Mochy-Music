package com.mochyy.mochymusic.ui.player.share

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File

/**
 * Sends the actual audio file of a local song to another app, which is the only way
 * to pass on a TikTok import: it has no page on the internet to link to.
 * The file is copied into the share cache first, because the player's file lives
 * in app-private storage that the receiving app cannot read.
 */
object LocalFileShare {
    fun share(context: Context, localUri: String): Boolean {
        val source = runCatching { Uri.parse(localUri) }.getOrNull() ?: return false
        if (!source.scheme.equals("file", ignoreCase = true)) return false
        val path = source.path ?: return false
        val file = File(path)
        if (!file.exists() || file.length() == 0L) return false

        val dir = File(context.cacheDir, "song_share").apply { mkdirs() }
        val target = File(dir, "${System.currentTimeMillis()}_${file.name}")
        val copied = runCatching { file.copyTo(target, overwrite = true) }.isSuccess
        if (!copied) return false

        val uri = runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.FileProvider", target)
        }.getOrNull() ?: return false

        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mimeOf(file.extension)
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, file.name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(intent, null).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(chooser) }.isSuccess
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
