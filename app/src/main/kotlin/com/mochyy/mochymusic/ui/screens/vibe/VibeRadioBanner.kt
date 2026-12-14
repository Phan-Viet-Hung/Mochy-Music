// the two feature doors on the library page: a neon constellation for the vibe map and a live dial for the personal station

package com.mochyy.mochymusic.ui.screens.vibe

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mochyy.mochymusic.R
import com.mochyy.mochymusic.ui.theme.InterFontFamily
import com.mochyy.mochymusic.ui.theme.RoundedCornerShape
import kotlin.math.PI
import kotlin.math.sin

@Composable
fun VibeRadioBanner(
    onOpenVibeMap: () -> Unit,
    onOpenRadio: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val transition = rememberInfiniteTransition(label = "vibe-radio-banner")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = (2 * PI).toFloat(),
        animationSpec = infiniteRepeatable(tween(9_000, easing = LinearEasing), RepeatMode.Restart),
        label = "phase",
    )
    Row(
        modifier = modifier.fillMaxWidth().height(108.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        BannerCard(
            title = stringResource(R.string.vibemap_entry_title),
            body = stringResource(R.string.vibemap_entry_body),
            background = Brush.linearGradient(listOf(Color(0xFF08132E), Color(0xFF1D1048), Color(0xFF35104F))),
            glow = Color(0xFF6C7CFF),
            onClick = onOpenVibeMap,
            modifier = Modifier.weight(1f),
        ) {
            VibeConstellation(phase = phase, color = Color(0xFF8FE9FF), accent = Color(0xFFFF6AD5))
        }
        BannerCard(
            title = stringResource(R.string.myradio_entry_title),
            body = stringResource(R.string.myradio_entry_body),
            background = Brush.linearGradient(listOf(Color(0xFF2A0A25), Color(0xFF3B1038), Color(0xFF4A1A10))),
            glow = Color(0xFFFF4FD8),
            onClick = onOpenRadio,
            modifier = Modifier.weight(1f),
        ) {
            RadioBars(phase = phase)
        }
    }
}

@Composable
private fun BannerCard(
    title: String,
    body: String,
    background: Brush,
    glow: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    art: @Composable () -> Unit,
) {
    Box(
        modifier = modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(20.dp))
            .background(background)
            .clickable(onClick = onClick),
    ) {
        Box(modifier = Modifier.align(Alignment.CenterEnd).fillMaxWidth(0.62f).fillMaxHeight()) {
            art()
        }
        // a soft neon edge so the card reads as lit rather than painted
        Box(
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(12.dp)
                .fillMaxWidth(0.72f),
        ) {
            Column {
                Text(
                    text = title,
                    color = Color.White,
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp,
                    lineHeight = 18.sp,
                )
                Text(
                    text = body,
                    color = glow.copy(alpha = 0.92f),
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.Medium,
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                    modifier = Modifier.padding(top = 3.dp),
                )
            }
        }
    }
}

@Composable
private fun VibeConstellation(phase: Float, color: Color, accent: Color) {
    Canvas(modifier = Modifier.fillMaxWidth().fillMaxHeight()) {
        val points = listOf(
            Offset(0.22f, 0.72f), Offset(0.40f, 0.44f), Offset(0.58f, 0.62f),
            Offset(0.74f, 0.30f), Offset(0.86f, 0.56f), Offset(0.50f, 0.84f),
            Offset(0.66f, 0.86f), Offset(0.18f, 0.36f),
        )
        val links = listOf(0 to 1, 1 to 2, 1 to 3, 2 to 3, 2 to 4, 2 to 5, 5 to 6, 0 to 7, 7 to 1)
        links.forEach { (a, b) ->
            val p1 = Offset(points[a].x * size.width, points[a].y * size.height)
            val p2 = Offset(points[b].x * size.width, points[b].y * size.height)
            drawLine(
                color = color.copy(alpha = 0.16f),
                start = p1,
                end = p2,
                strokeWidth = 1.1.dp.toPx(),
            )
        }
        points.forEachIndexed { index, point ->
            val center = Offset(point.x * size.width, point.y * size.height)
            val pulse = 0.65f + 0.35f * sin(phase + index * 0.9f)
            val dotColor = if (index % 3 == 0) accent else color
            drawCircle(dotColor.copy(alpha = 0.14f * pulse), radius = 7.dp.toPx(), center = center)
            drawCircle(dotColor.copy(alpha = 0.88f * pulse), radius = 2.1.dp.toPx(), center = center)
            drawCircle(Color.White.copy(alpha = 0.55f * pulse), radius = 0.9.dp.toPx(), center = center)
        }
    }
}

@Composable
private fun RadioBars(phase: Float) {
    Canvas(modifier = Modifier.fillMaxWidth().fillMaxHeight()) {
        val count = 9
        val barWidth = 3.dp.toPx()
        val gap = 4.dp.toPx()
        val total = count * barWidth + (count - 1) * gap
        val startX = size.width - total - 8.dp.toPx()
        val centerY = size.height * 0.56f
        val maxHeight = size.height * 0.40f
        for (i in 0 until count) {
            val height = maxHeight * (0.28f + 0.72f * (0.5f + 0.5f * sin(phase * 1.4f + i * 0.85f)))
            val x = startX + i * (barWidth + gap)
            val top = centerY - height / 2f
            drawLine(
                brush = Brush.verticalGradient(
                    listOf(Color(0xFFFF7AD9), Color(0xFFFFB45C)),
                    startY = top,
                    endY = top + height,
                ),
                start = Offset(x + barWidth / 2f, top),
                end = Offset(x + barWidth / 2f, top + height),
                strokeWidth = barWidth,
            )
        }
        // on-air dot
        val dotPulse = 0.55f + 0.45f * (0.5f + 0.5f * sin(phase * 2f))
        drawCircle(Color(0xFFFF5B8A).copy(alpha = 0.25f * dotPulse), radius = 6.dp.toPx(), center = Offset(size.width - 12.dp.toPx(), 12.dp.toPx()))
        drawCircle(Color(0xFFFF7AAE).copy(alpha = 0.9f * dotPulse), radius = 2.2.dp.toPx(), center = Offset(size.width - 12.dp.toPx(), 12.dp.toPx()))
    }
}
