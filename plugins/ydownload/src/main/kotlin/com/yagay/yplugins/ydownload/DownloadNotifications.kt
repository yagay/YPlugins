package com.yagay.yplugins.ydownload

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import com.yagay.yplugins.ydownload.api.YDownloadItem
import com.yagay.yplugins.ydownload.api.YDownloadState
import java.util.Locale

/** Host-process notifications for private downloads with progress and pause/resume/cancel actions. */
internal class DownloadNotifications(private val context: Context) {
    companion object {
        private const val CHANNEL = "ydownload_hosted"
        private const val BASE_ID = 21000
        private const val RECEIVER = "com.yagay.yplugs.hosted.HostedActionReceiver"
        private const val MAIN = "com.yagay.yplugs.MainActivity"
        const val PREFS = "yplugs_hosted_actions"
        const val KEY_PENDING = "pending"

        fun notificationId(taskId: String): Int = BASE_ID + ((taskId.hashCode() and 0x7fffffff) % 20000)

        fun consumeActions(context: Context, pluginId: String): List<Pair<String, String>> {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val raw = prefs.getString(KEY_PENDING, "[]") ?: "[]"
            val out = ArrayList<Pair<String, String>>()
            val remaining = org.json.JSONArray()
            try {
                val array = org.json.JSONArray(raw)
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    if (item.optString("plugin") == pluginId) {
                        out.add(item.optString("action") to item.optString("taskId"))
                    } else remaining.put(item)
                }
            } catch (_: Exception) { }
            if (out.isNotEmpty()) prefs.edit().putString(KEY_PENDING, remaining.toString()).apply()
            return out
        }
    }

    private val manager = context.getSystemService(NotificationManager::class.java)

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        manager?.createNotificationChannel(NotificationChannel(CHANNEL, "YDownload", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Download progress, completion and pause/resume actions"
            setShowBadge(false)
        })
    }

    private fun action(context: Context, label: String, action: String, taskId: String, icon: Int): Notification.Action {
        val intent = Intent().setClassName(context.packageName, RECEIVER)
            .putExtra("plugin_id", "ydownload")
            .putExtra("action", action)
            .putExtra("task_id", taskId)
        val request = (taskId + action).hashCode() and 0x7fffffff
        val pending = PendingIntent.getBroadcast(context, request, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Action.Builder(icon, label, pending).build()
    }

    private fun contentIntent(taskId: String): PendingIntent {
        val intent = Intent().setClassName(context.packageName, MAIN)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra("plugin_id", "ydownload")
            .putExtra("task_id", taskId)
        return PendingIntent.getActivity(context, notificationId(taskId), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun human(bytes: Long): String {
        val units = arrayOf("B", "KiB", "MiB", "GiB", "TiB")
        var value = bytes.coerceAtLeast(0L).toDouble()
        var index = 0
        while (value >= 1024.0 && index < units.size - 1) { value /= 1024.0; index++ }
        return if (index == 0) "${value.toLong()} ${units[index]}" else String.format(Locale.US, "%.1f %s", value, units[index])
    }

    fun notifyProgress(item: YDownloadItem) {
        val mgr = manager ?: return
        ensureChannel()
        val total = item.totalBytes
        val percent = item.progress?.let { (it * 100).toInt().coerceIn(0, 100) } ?: -1
        val text = when (item.state) {
            YDownloadState.Downloading, YDownloadState.Connecting -> "${human(item.downloadedBytes)}" +
                (if (total > 0) " / ${human(total)}" else "") + " · ${human(item.speedBytesPerSecond)}/s" +
                (if (percent >= 0) " · $percent%" else "")
            YDownloadState.Paused -> "Paused · ${human(item.downloadedBytes)}" + (if (total > 0) " / ${human(total)}" else "")
            YDownloadState.Pending, YDownloadState.Scheduled -> "Waiting"
            else -> item.state.name
        }
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(context, CHANNEL) else Notification.Builder(context)
        builder.setSmallIcon(if (item.state == YDownloadState.Completed) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_sys_download)
            .setContentTitle(item.fileName)
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentIntent(item.id))
        if (item.state == YDownloadState.Downloading || item.state == YDownloadState.Connecting) {
            builder.setOngoing(true)
            if (percent >= 0) builder.setProgress(100, percent, false) else builder.setProgress(0, 0, true)
            builder.addAction(action(context, "Pause", "pause", item.id, android.R.drawable.ic_media_pause))
            builder.addAction(action(context, "Cancel", "cancel", item.id, android.R.drawable.ic_menu_close_clear_cancel))
        } else if (item.state == YDownloadState.Paused) {
            builder.setOngoing(false)
            if (percent >= 0) builder.setProgress(100, percent, false)
            builder.addAction(action(context, "Resume", "resume", item.id, android.R.drawable.ic_media_play))
            builder.addAction(action(context, "Cancel", "cancel", item.id, android.R.drawable.ic_menu_close_clear_cancel))
        } else if (item.state == YDownloadState.Pending || item.state == YDownloadState.Scheduled) {
            builder.setOngoing(false)
            builder.addAction(action(context, "Cancel", "cancel", item.id, android.R.drawable.ic_menu_close_clear_cancel))
        } else if (item.state == YDownloadState.Completed) {
            builder.setOngoing(false).setAutoCancel(true)
            if (item.outputUri != null) {
                val open = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(item.outputUri), item.mimeType.ifBlank { "*/*" })
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                builder.setContentIntent(PendingIntent.getActivity(context, notificationId(item.id) + 1, open,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            }
        } else {
            builder.setOngoing(false).setAutoCancel(true)
        }
        try { mgr.notify(notificationId(item.id), builder.build()) } catch (_: RuntimeException) { }
    }

    fun notifyCompleted(item: YDownloadItem) {
        val mgr = manager ?: return
        ensureChannel()
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(context, CHANNEL) else Notification.Builder(context)
        builder.setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(item.fileName)
            .setContentText("Download completed · ${human(item.downloadedBytes)}")
            .setAutoCancel(true)
            .setContentIntent(contentIntent(item.id))
        if (item.outputUri != null) {
            val open = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(item.outputUri), item.mimeType.ifBlank { "*/*" })
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            builder.setContentIntent(PendingIntent.getActivity(context, notificationId(item.id) + 1, open,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        }
        try { mgr.notify(notificationId(item.id), builder.build()) } catch (_: RuntimeException) { }
    }

    fun cancel(taskId: String) {
        try { manager?.cancel(notificationId(taskId)) } catch (_: RuntimeException) { }
    }

    fun clearAll() {
        try { manager?.cancelAll() } catch (_: RuntimeException) { }
    }
}
