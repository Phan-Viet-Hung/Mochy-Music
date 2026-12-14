package com.mochyy.mochymusic.ui.player.menu

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mochyy.mochymusic.LocalPlayerConnection
import com.mochyy.mochymusic.bookmark.SongBookmarks
import com.mochyy.mochymusic.ui.component.sheetHandleRoom
import kotlinx.coroutines.delay

private val Muted = Color(0xFFAAAAAA)

/** Timestamps dropped into the current song; tapping one jumps playback there. */
@Composable
fun BookmarkSheet(onDismiss: () -> Unit) {
    val playerConnection = LocalPlayerConnection.current ?: return
    val player = playerConnection.player
    val metadata by playerConnection.mediaMetadata.collectAsState()
    val songId = metadata?.id
    val context = LocalContext.current

    var marks by remember(songId) {
        mutableStateOf(songId?.let { SongBookmarks.times(context, it) } ?: emptyList())
    }
    var position by remember { mutableLongStateOf(player.currentPosition) }
    LaunchedEffect(player) {
        while (true) {
            position = player.currentPosition
            delay(300L)
        }
    }

    MenuSheetSurface(onDismiss = onDismiss, halfDetent = 0.6f, fullDetent = 0.9f) { _ ->
        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .padding(top = sheetHandleRoom())
                .padding(horizontal = 24.dp)
                .padding(top = 10.dp, bottom = 28.dp),
        ) {
            Text(
                text = "Mốc thời gian",
                color = Color.White,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = metadata?.title ?: "Chưa có bài nào đang phát",
                color = Muted,
                fontSize = 13.sp,
            )
            Spacer(modifier = Modifier.height(16.dp))

            SheetActionTile(
                label = "Đặt mốc tại ${SongBookmarks.format(position)}",
                modifier = Modifier.fillMaxWidth(),
                enabled = songId != null,
                onClick = {
                    val id = songId ?: return@SheetActionTile
                    marks = SongBookmarks.add(context, id, player.currentPosition)
                },
            )
            Spacer(modifier = Modifier.height(16.dp))

            if (marks.isEmpty()) {
                Text(
                    text = "Chưa có mốc nào. Đặt mốc để nhảy nhanh tới một câu hát, một đoạn solo " +
                        "hay một chỗ cần nghe lại.",
                    color = Muted,
                    fontSize = 13.sp,
                )
            } else {
                marks.forEach { mark ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = SongBookmarks.format(mark),
                            color = Color.White,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .weight(1f)
                                .clickable(enabled = songId != null) {
                                    player.seekTo(mark)
                                }
                                .padding(vertical = 12.dp),
                        )
                        TextButton(
                            onClick = {
                                val id = songId ?: return@TextButton
                                marks = SongBookmarks.remove(context, id, mark)
                            },
                        ) {
                            Text("Xoá", color = Muted)
                        }
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Chạm vào một mốc để nhảy tới đó.",
                    color = Muted,
                    fontSize = 12.sp,
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
        }
    }
}
