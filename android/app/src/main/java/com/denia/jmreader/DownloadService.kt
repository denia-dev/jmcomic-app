package com.denia.jmreader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Foreground service that keeps download coroutines alive when the app
 * goes to the background (issue: multi-volume downloads vanished after
 * leaving the app — the process was killed and tasks were memory-only).
 *
 * The service itself does no downloading; DownloadManager owns the work
 * and calls start/update/stop. Everything here is best-effort: if the
 * notification permission is denied the notification stays hidden but
 * the service still runs, and if the system refuses the start the
 * download continues in-process with the persisted task record as the
 * safety net.
 */
class DownloadService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (DownloadManager.tasks.none { it.state == DownloadManager.State.RUNNING }) {
            stopSelf()
            return START_NOT_STICKY
        }
        val notification = buildNotification(this)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notification)
        }
        running = true
        // Not sticky: if the process is killed anyway, persisted tasks
        // restore as paused on next launch — a zombie service with no
        // work would just hold a notification.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "downloads"
        private const val NOTIF_ID = 2001
        @Volatile private var running = false
        private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

        fun start(context: Context) {
            runCatching {
                ContextCompat.startForegroundService(
                    context, Intent(context, DownloadService::class.java))
            }
        }

        fun stop(context: Context) {
            running = false
            runCatching {
                context.stopService(Intent(context, DownloadService::class.java))
            }
        }

        /** Refresh the ongoing notification with current phase progress.
         *  Always reads DownloadManager.tasks on the main thread to avoid
         *  racing Compose snapshot state mutations. */
        fun update(context: Context?) {
            val ctx = context?.applicationContext ?: return
            if (!running) return
            val post = Runnable {
                if (!running) return@Runnable
                runCatching {
                    val nm = ctx.getSystemService(NotificationManager::class.java)
                    nm?.notify(NOTIF_ID, buildNotification(ctx))
                }
            }
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                post.run()
            } else {
                mainHandler.post(post)
            }
        }

        private fun buildNotification(context: Context): Notification {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm?.getNotificationChannel(CHANNEL_ID) == null) {
                nm?.createNotificationChannel(NotificationChannel(
                    CHANNEL_ID, "下载", NotificationManager.IMPORTANCE_LOW))
            }
            val active = DownloadManager.tasks
                .filter { it.state == DownloadManager.State.RUNNING }
            val first = active.firstOrNull()
            val text = when {
                first == null -> "下载中"
                active.size > 1 ->
                    "${first.title} · ${DownloadManager.statusText(first)}（共 ${active.size} 个任务）"
                else -> "${first.title} · ${DownloadManager.statusText(first)}"
            }
            val tap = PendingIntent.getActivity(
                context, 0,
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("JM Reader 下载")
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(tap)
            if (first != null && first.total > 0) {
                builder.setProgress(first.total, first.done.coerceAtMost(first.total), false)
            } else {
                builder.setProgress(0, 0, true)
            }
            return builder.build()
        }
    }
}
