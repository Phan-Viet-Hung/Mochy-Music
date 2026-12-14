package com.mochyy.mochymusic.tiktok

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.mochyy.mochymusic.R

/**
 * Downloads started from the share sheet finish while the app is in the background,
 * so the only place to say "1 of 3, still going" is the notification shade.
 * Without the notification permission it stays quiet and the in-app toast still runs.
 */
internal object TikTokImportNotifier {
    private const val ChannelId = "tiktok_import"
    private const val NotificationId = 4343

    fun progress(context: Context, done: Int, total: Int) {
        if (!allowed(context)) return
        val text = if (total <= 1) {
            "Đang tải video TikTok…"
        } else {
            "Đang tải ${(done + 1).coerceAtMost(total)}/$total video TikTok…"
        }
        post(context, text, done, total, ongoing = true, timeoutMs = 0L)
    }

    fun finished(context: Context, result: TikTokImporter.BatchResult) {
        if (!allowed(context)) return
        post(
            context = context,
            text = TikTokImporter.summary(result),
            done = result.items.size,
            total = result.items.size,
            ongoing = false,
            timeoutMs = 8_000L,
        )
    }

    private fun post(
        context: Context,
        text: String,
        done: Int,
        total: Int,
        ongoing: Boolean,
        timeoutMs: Long,
    ) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(ChannelId, "TikTok import", NotificationManager.IMPORTANCE_LOW),
            )
        }
        val launchIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)
        val contentIntent = launchIntent?.let {
            PendingIntent.getActivity(
                context,
                0,
                it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        val builder = NotificationCompat.Builder(context, ChannelId)
            .setSmallIcon(R.drawable.mochy_notification)
            .setContentTitle("Mochy · TikTok")
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
        if (total > 0) builder.setProgress(total, done.coerceIn(0, total), false)
        if (contentIntent != null) builder.setContentIntent(contentIntent)
        if (timeoutMs > 0L) builder.setTimeoutAfter(timeoutMs)
        runCatching { manager.notify(NotificationId, builder.build()) }
    }

    private fun allowed(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
}
