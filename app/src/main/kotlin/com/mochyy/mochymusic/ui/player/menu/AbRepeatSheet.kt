package com.mochyy.mochymusic.ui.player.menu

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mochyy.mochymusic.LocalPlayerConnection
import com.mochyy.mochymusic.ui.component.sheetHandleRoom
import kotlinx.coroutines.delay

private val Muted = Color(0xFFAAAAAA)

/**
 * Sets the two points of the practice loop from wherever playback is right now.
 * A phone cannot scrub to a millisecond by finger, so the points are taken from
 * the player instead of parsed from typed times.
 */
@Composable
fun AbRepeatSheet(onDismiss: () -> Unit) {
    val playerConnection = LocalPlayerConnection.current ?: return
    val abRepeat = playerConnection.service.abRepeat
    val player = playerConnection.player

    var position by remember { mutableLongStateOf(player.currentPosition) }
    LaunchedEffect(player) {
        while (true) {
            position = player.currentPosition
            delay(200L)
        }
    }

    MenuSheetSurface(onDismiss = onDismiss, halfDetent = 0.54f, fullDetent = 0.8f) { _ ->
        val closeSheet = LocalMenuSheetClose.current
        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .padding(top = sheetHandleRoom())
                .padding(horizontal = 24.dp)
                .padding(top = 10.dp, bottom = 28.dp),
        ) {
            Text(
                text = "Lặp đoạn A-B",
                color = Color.White,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(14.dp))

            Text(
                text = "Tua đến chỗ bắt đầu rồi đặt A, tua đến chỗ kết thúc rồi đặt B. " +
                    "Nhạc sẽ tự quay lại A mỗi khi chạm B.",
                color = Muted,
                fontSize = 13.sp,
            )
            Spacer(modifier = Modifier.height(16.dp))

            Text(
                text = "Vị trí hiện tại: ${formatRemaining(position)}",
                color = Color.White,
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(16.dp))

            Row(modifier = Modifier.fillMaxWidth()) {
                SheetActionTile(
                    label = "Đặt A",
                    modifier = Modifier.weight(1f),
                    onClick = { abRepeat.setStart(player.currentPosition) },
                )
                Spacer(modifier = Modifier.width(10.dp))
                SheetActionTile(
                    label = "Đặt B",
                    modifier = Modifier.weight(1f),
                    enabled = abRepeat.hasStart && position > abRepeat.startMs,
                    onClick = { abRepeat.setEnd(player.currentPosition) },
                )
            }
            Spacer(modifier = Modifier.height(16.dp))

            val rangeLabel = when {
                abRepeat.isActive -> "Đang lặp ${formatRemaining(abRepeat.startMs)} → ${formatRemaining(abRepeat.endMs)}"
                abRepeat.hasStart -> "Đã đặt A ở ${formatRemaining(abRepeat.startMs)}, chưa có B"
                else -> "Chưa đặt điểm nào"
            }
            Text(text = rangeLabel, color = Muted, fontSize = 13.sp)
            Spacer(modifier = Modifier.height(18.dp))

            SheetActionTile(
                label = "Tắt lặp A-B",
                modifier = Modifier.fillMaxWidth(),
                enabled = abRepeat.hasStart,
                onClick = {
                    abRepeat.clear()
                    closeSheet()
                },
            )
        }
    }
}
