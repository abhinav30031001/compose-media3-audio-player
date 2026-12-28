package com.ytmusic.clone.data.local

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
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.ytmusic.clone.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Keeps active song/playlist downloads alive under Android Doze and when the UI is closed,
 * displaying a low-importance progress notification with a Cancel action.
 */
class DownloadForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observerStarted = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL_ALL) {
            DownloadManager.cancelActiveDownloads(this)
            stopForegroundAndSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_RESUME_PENDING) {
            DownloadManager.resumePendingBatch(this)
        }

        val initialQueue = DownloadManager.activeDownloadQueue.value
        val initialProgress = DownloadManager.downloadProgress.value
        promoteToForeground(buildNotification(initialQueue.size, initialQueue.firstOrNull()?.title, initialProgress))

        if (!observerStarted) {
            observerStarted = true
            serviceScope.launch {
                var lastKey: Triple<Int, String?, Int>? = null
                combine(
                    DownloadManager.activeDownloadQueue,
                    DownloadManager.downloadProgress
                ) { queue, progress -> Pair(queue, progress) }
                    .collect { (queue, progress) ->
                        if (queue.isEmpty()) {
                            lastKey = null
                            stopForegroundAndSelf()
                        } else {
                            val current = queue.firstOrNull()
                            val pct = current?.id?.let { progress[it] } ?: progress.values.firstOrNull() ?: 0f
                            val progressInt = (pct * 100f).toInt().coerceIn(0, 100)
                            val key = Triple(queue.size, current?.id, progressInt)
                            if (key != lastKey) {
                                lastKey = key
                                val notif = buildNotification(queue.size, current?.title, progress, current?.id)
                                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                                nm?.notify(NOTIF_ID, notif)
                            }
                        }
                    }
            }
        }
        return START_NOT_STICKY
    }

    private fun promoteToForeground(notification: Notification) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIF_ID, notification)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to promote download service: ${e.javaClass.simpleName}")
            stopSelf()
        }
    }

    private fun stopForegroundAndSelf() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) {}
        stopSelf()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Offline Downloads",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Shows progress for offline music downloads"
                    setShowBadge(false)
                }
                nm.createNotificationChannel(channel)
            }
        }
    }

    private fun buildNotification(
        queueSize: Int,
        currentTitle: String?,
        progressMap: Map<String, Float>,
        currentId: String? = null
    ): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val cancelIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, DownloadForegroundService::class.java).apply {
                action = ACTION_CANCEL_ALL
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val pct = currentId?.let { progressMap[it] } ?: progressMap.values.firstOrNull() ?: 0f
        val progressInt = (pct * 100f).toInt().coerceIn(0, 100)
        val title = when {
            queueSize <= 1 -> "Downloading offline"
            else -> "Downloading ($queueSize remaining)"
        }
        val text = currentTitle?.takeIf { it.isNotBlank() } ?: "Preparing audio..."

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(100, progressInt, progressInt <= 1)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelIntent)
            .build()
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "DownloadFgService"
        private const val CHANNEL_ID = "ytmusic_downloads"
        private const val NOTIF_ID = 4091
        const val ACTION_CANCEL_ALL = "com.ytmusic.clone.ACTION_CANCEL_DOWNLOADS"
        const val ACTION_RESUME_PENDING = "com.ytmusic.clone.ACTION_RESUME_PENDING_DOWNLOADS"

        fun start(context: Context) {
            try {
                val intent = Intent(context.applicationContext, DownloadForegroundService::class.java)
                ContextCompat.startForegroundService(context.applicationContext, intent)
            } catch (e: Exception) {
                Log.w(TAG, "Could not start DownloadForegroundService: ${e.javaClass.simpleName}")
            }
        }
    }
}
