// TikTokImportDialog.kt

package com.mochyy.mochymusic.ui.screens.playlist

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.mochyy.mochymusic.LocalDatabase
import com.mochyy.mochymusic.LocalPlayerConnection
import com.mochyy.mochymusic.extensions.toMediaItem
import com.mochyy.mochymusic.playback.queues.ListQueue
import com.mochyy.mochymusic.tiktok.TikTokImporter
import com.mochyy.mochymusic.ui.component.LocalPlayerBottomSheetState
import com.mochyy.mochymusic.ui.component.TopToaster
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// the whole bulk import in one place: the links it found, what is downloading, and what came back for each one
@Composable
fun TikTokImportDialog(
    playlistId: String,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val database = LocalDatabase.current
    val playerConnection = LocalPlayerConnection.current
    val playerSheet = LocalPlayerBottomSheetState.current
    val scope = rememberCoroutineScope()

    // the quick settings tile and share sheet put the link on the clipboard before opening this
    var input by rememberSaveable { mutableStateOf(clipboardTikTok(context)) }
    var audioOnly by remember { mutableStateOf(TikTokImporter.isAudioOnlyDefault(context)) }
    var importing by remember { mutableStateOf(false) }
    var done by remember { mutableIntStateOf(0) }
    var total by remember { mutableIntStateOf(0) }
    var currentUrl by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<TikTokImporter.ItemResult>>(emptyList()) }
    val links = remember(input) { TikTokImporter.extractTikTokUrls(input) }

    fun play(songId: String?) {
        val id = songId ?: return
        scope.launch {
            val song = withContext(Dispatchers.IO) { database.song(id).first() } ?: return@launch
            playerConnection?.playQueue(
                ListQueue(
                    title = song.song.title,
                    items = listOf(song.toMediaItem()),
                ),
            )
            playerSheet?.expandSoft()
            onDismiss()
        }
    }

    fun startImport(raw: String, forceRedownload: Boolean = false) {
        if (importing) return
        importing = true
        done = 0
        total = 0
        currentUrl = ""
        results = emptyList()
        scope.launch {
            val result = TikTokImporter.importBatch(
                context = context,
                database = database,
                rawInput = raw,
                targetPlaylistId = playlistId,
                audioOnly = audioOnly,
                forceRedownload = forceRedownload,
                onProgress = { d, t, url ->
                    done = d
                    total = t
                    currentUrl = url
                },
            )
            importing = false
            results = result.items
            val failed = result.items.filter { it.status == TikTokImporter.Status.FAILED }
            TopToaster.show(TikTokImporter.summary(result))
            // a single new song just lands in the playlist and the box gets out of the way, a batch stays so every
            // link's outcome is readable and the failures can be tried again
            if (result.items.size == 1 && failed.isEmpty() && result.existing == 0) {
                onDismiss()
            } else {
                input = failed.joinToString("\n") { it.url }
            }
        }
    }

    fun retry(url: String, forceRedownload: Boolean) {
        if (importing) return
        importing = true
        done = 0
        total = 0
        currentUrl = url
        scope.launch {
            val result = TikTokImporter.importBatch(
                context = context,
                database = database,
                rawInput = url,
                targetPlaylistId = playlistId,
                audioOnly = audioOnly,
                forceRedownload = forceRedownload,
            )
            val item = result.items.firstOrNull()
            importing = false
            if (item != null) results = results.map { if (it.url == url) item else it }
            TopToaster.show(TikTokImporter.summary(result))
        }
    }

    Dialog(
        onDismissRequest = { if (!importing) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surface,
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.9f)
                .padding(horizontal = 12.dp, vertical = 24.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(20.dp),
            ) {
                Text(
                    text = if (links.size > 1) "Nhập ${links.size} link TikTok" else "Nhập link TikTok",
                    style = MaterialTheme.typography.headlineSmall,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "Dán một hoặc nhiều link, mỗi dòng một link.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    label = { Text("Link TikTok") },
                    placeholder = { Text("https://www.tiktok.com/...") },
                    minLines = 3,
                    maxLines = 5,
                    enabled = !importing,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(
                        enabled = !importing,
                        onClick = { input = clipboardTikTok(context) },
                    ) {
                        Text("Dán")
                    }
                    TextButton(
                        enabled = !importing && input.isNotEmpty(),
                        onClick = { input = "" },
                    ) {
                        Text("Xoá")
                    }
                    Spacer(Modifier.weight(1f))
                    Text(
                        text = if (links.isEmpty()) "Chưa có link" else "${links.size} link",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = audioOnly,
                        onCheckedChange = {
                            audioOnly = it
                            TikTokImporter.setAudioOnlyDefault(context, it)
                        },
                        enabled = !importing,
                    )
                    Text(
                        text = "Chỉ tải âm thanh (nhẹ hơn)",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }

                if (importing) {
                    Spacer(Modifier.height(8.dp))
                    LinearProgressIndicator(
                        progress = { if (total > 0) done.toFloat() / total else 0f },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = if (total > 0) "Đang tải $done/$total..." else "Đang chuẩn bị...",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (currentUrl.isNotBlank()) {
                        Text(
                            text = currentUrl,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                Spacer(Modifier.height(12.dp))
                when {
                    results.isNotEmpty() -> {
                        Text("Kết quả", style = MaterialTheme.typography.titleSmall)
                        Spacer(Modifier.height(6.dp))
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            items(results, key = { it.url }) { item ->
                                TikTokResultRow(
                                    item = item,
                                    enabled = !importing,
                                    onOpen = { play(item.songId) },
                                    onRetry = { force -> retry(item.url, force) },
                                )
                            }
                        }
                    }

                    links.isNotEmpty() && !importing -> {
                        Text("Sẽ tải", style = MaterialTheme.typography.titleSmall)
                        Spacer(Modifier.height(6.dp))
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            itemsIndexed(links) { index, link ->
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = "${index + 1}.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.width(28.dp),
                                    )
                                    Text(
                                        text = link,
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }

                    else -> Spacer(Modifier.weight(1f))
                }

                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        enabled = !importing,
                        onClick = onDismiss,
                    ) {
                        Text("Đóng")
                    }
                    Spacer(Modifier.width(8.dp))
                    Button(
                        enabled = !importing && links.isNotEmpty(),
                        onClick = { startImport(input) },
                    ) {
                        Text(
                            when {
                                importing -> if (total > 0) "Đang tải $done/$total" else "Đang tải..."
                                results.isNotEmpty() && links.isEmpty() -> "Đã xong"
                                results.isNotEmpty() -> "Tải lại ${links.size} link lỗi"
                                links.size > 1 -> "Tải ${links.size} video"
                                else -> "Tải về"
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TikTokResultRow(
    item: TikTokImporter.ItemResult,
    enabled: Boolean,
    onOpen: () -> Unit,
    onRetry: (forceRedownload: Boolean) -> Unit,
) {
    val label: String
    val tint: Color
    when (item.status) {
        TikTokImporter.Status.ADDED -> {
            label = "Đã thêm vào TikTok"
            tint = MaterialTheme.colorScheme.primary
        }
        TikTokImporter.Status.EXISTS -> {
            label = "Đã có trong thư viện"
            tint = MaterialTheme.colorScheme.tertiary
        }
        TikTokImporter.Status.FAILED -> {
            label = item.error ?: "Tải thất bại"
            tint = MaterialTheme.colorScheme.error
        }
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.title?.takeIf { it.isNotBlank() } ?: item.url,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                text = label,
                color = tint,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (item.songId != null) {
            TextButton(enabled = enabled, onClick = onOpen) { Text("Mở") }
        }
        when (item.status) {
            TikTokImporter.Status.EXISTS ->
                TextButton(enabled = enabled, onClick = { onRetry(true) }) { Text("Tải lại") }
            TikTokImporter.Status.FAILED ->
                TextButton(enabled = enabled, onClick = { onRetry(false) }) { Text("Thử lại") }
            TikTokImporter.Status.ADDED -> Unit
        }
    }
}

private fun clipboardTikTok(context: Context): String {
    val text = runCatching {
        (context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager)
            ?.primaryClip
            ?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)
            ?.coerceToText(context)
            ?.toString()
    }.getOrNull().orEmpty()
    return if (TikTokImporter.extractTikTokUrl(text) != null) text else ""
}
