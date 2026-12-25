package com.aniliberty.tracker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log

/**
 * ForegroundService (type=dataSync) keeping downloads alive when the app moves to the background
 * or the screen turns off, with a partial WakeLock and live ongoing progress notification.
 */
class DownloadForegroundService : Service() {
    companion object {
        private const val TAG = "LainyDownloadFGS"
        const val CHANNEL_ID = "downloads_channel"
        const val NOTIF_ID_ONGOING = 4201
        const val NOTIF_ID_COMPLETE = 4202
        const val ACTION_START_OR_SYNC = "com.aniliberty.tracker.action.DOWNLOAD_SYNC"
        const val ACTION_CANCEL_ALL = "com.aniliberty.tracker.action.DOWNLOAD_CANCEL_ALL"
        const val EXTRA_OPEN_DOWNLOADS = "open_downloads_tab"
        private const val WAKE_LOCK_TIMEOUT_MS = 30 * 60 * 1000L
        private const val NOTIF_THROTTLE_MS = 600L

        fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
                if (nm.getNotificationChannel(CHANNEL_ID) != null) return
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    I18n.tr("Загрузки", "Downloads"),
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = I18n.tr("Прогресс фоновой загрузки серий", "Background episode download progress")
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                }
                nm.createNotificationChannel(ch)
            }
        }

        fun startOrUpdate(context: Context): Boolean {
            val appCtx = context.applicationContext
            ensureChannel(appCtx)
            val intent = Intent(appCtx, DownloadForegroundService::class.java).apply {
                action = ACTION_START_OR_SYNC
            }
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    appCtx.startForegroundService(intent)
                } else {
                    appCtx.startService(intent)
                }
                true
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to start foreground service: ${t.message}")
                false
            }
        }

        fun showPendingResumeNotification(context: Context, pendingCount: Int) {
            val appCtx = context.applicationContext
            ensureChannel(appCtx)
            val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val openPi = buildOpenDownloadsPendingIntent(appCtx)
            val title = I18n.tr(
                "Незавершённые загрузки ($pendingCount)",
                "Pending downloads ($pendingCount)"
            )
            val text = I18n.tr(
                "Нажмите, чтобы возобновить загрузку серий",
                "Tap to resume episode downloads"
            )
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(appCtx, CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(appCtx)
            }
            builder
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(title)
                .setContentText(text)
                .setAutoCancel(true)
                .setContentIntent(openPi)
            try {
                nm.notify(NOTIF_ID_COMPLETE, builder.build())
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to show pending resume notification: ${t.message}")
            }
        }

        private fun buildOpenDownloadsPendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(EXTRA_OPEN_DOWNLOADS, true)
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
            return PendingIntent.getActivity(context, 4201, intent, flags)
        }
    }

    private lateinit var downloadManager: DownloadManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastNotifTimeMs = 0L
    private var lastNotifStatusKey = ""
    private var pendingNotifRunnable: Runnable? = null

    private val dmListener: () -> Unit = {
        syncNotificationAndLifecycle(force = false)
    }

    override fun onCreate() {
        super.onCreate()
        I18n.init(this)
        ensureChannel(this)
        downloadManager = App.getDownloadManager(this)
        downloadManager.addListener(dmListener)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL_ALL) {
            Log.i(TAG, "Cancel all requested from notification")
            downloadManager.cancelAllActiveTasks()
            releaseWakeLock()
            stopForegroundCompat()
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.cancel(NOTIF_ID_ONGOING)
            stopSelf()
            return START_NOT_STICKY
        }

        val initialTasks = downloadManager.tasksSnapshot()
        startForegroundCompat(buildOngoingNotification(initialTasks))
        acquireWakeLock()

        if (downloadManager.hasPendingQueuedTasks()) {
            downloadManager.resumePendingQueue()
        }

        syncNotificationAndLifecycle(force = true)
        return if (downloadManager.activeCount() > 0) START_STICKY else START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "Foreground service dataSync timeout reached (startId=$startId, fgsType=$fgsType)")
        releaseWakeLock()
        stopForegroundCompat()
        stopSelf()
    }

    override fun onDestroy() {
        pendingNotifRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingNotifRunnable = null
        if (::downloadManager.isInitialized) {
            downloadManager.removeListener(dmListener)
        }
        releaseWakeLock()
        super.onDestroy()
    }

    private fun startForegroundCompat(notification: Notification) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIF_ID_ONGOING,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(NOTIF_ID_ONGOING, notification)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "startForeground failed: ${t.message}", t)
        }
    }

    private fun stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Throwable) {}
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            val wl = wakeLock ?: pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "LainyAnimeTracker:DownloadWakeLock"
            ).apply {
                setReferenceCounted(false)
            }.also { wakeLock = it }
            if (!wl.isHeld) {
                wl.acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "WakeLock acquire failed: ${t.message}")
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let { wl ->
                if (wl.isHeld) wl.release()
            }
        } catch (_: Throwable) {}
    }

    private fun syncNotificationAndLifecycle(force: Boolean) {
        val tasks = downloadManager.tasksSnapshot()
        val activeTasks = tasks.filter { isActive(it.status) }
        if (activeTasks.isEmpty()) {
            pendingNotifRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingNotifRunnable = null
            releaseWakeLock()
            stopForegroundCompat()
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.cancel(NOTIF_ID_ONGOING)
            val (completed, errors, cancelledByUser) = downloadManager.consumeBatchSummary()
            if (!cancelledByUser && (completed > 0 || errors > 0)) {
                showCompletionNotification(completed, errors)
            }
            stopSelf()
            return
        }

        acquireWakeLock()
        val cur = activeTasks.firstOrNull { it.status != DownloadStatus.QUEUED } ?: activeTasks.first()
        val statusKey = "${cur.taskId}:${cur.status}:${activeTasks.size}"
        val now = System.currentTimeMillis()
        val statusChanged = statusKey != lastNotifStatusKey
        if (!force && !statusChanged && (now - lastNotifTimeMs) < NOTIF_THROTTLE_MS) {
            if (pendingNotifRunnable == null) {
                val delay = (NOTIF_THROTTLE_MS - (now - lastNotifTimeMs)).coerceAtLeast(100L)
                val r = Runnable {
                    pendingNotifRunnable = null
                    syncNotificationAndLifecycle(force = true)
                }
                pendingNotifRunnable = r
                mainHandler.postDelayed(r, delay)
            }
            return
        }

        lastNotifTimeMs = now
        lastNotifStatusKey = statusKey
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        try {
            nm.notify(NOTIF_ID_ONGOING, buildOngoingNotification(tasks))
        } catch (t: Throwable) {
            Log.w(TAG, "notify ongoing failed: ${t.message}")
        }
    }

    private fun buildOngoingNotification(tasks: List<DownloadTaskSnapshot>): Notification {
        val activeTasks = tasks.filter { isActive(it.status) }
        val cur = activeTasks.firstOrNull { it.status != DownloadStatus.QUEUED } ?: activeTasks.firstOrNull()
        val openPi = buildOpenDownloadsPendingIntent(this)

        val cancelIntent = Intent(this, DownloadForegroundService::class.java).apply {
            action = ACTION_CANCEL_ALL
        }
        val cancelFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        val cancelPi = PendingIntent.getService(this, 4202, cancelIntent, cancelFlags)

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        val dlLabel = I18n.tr("Скачивание", "Downloading")
        val title: String
        val body: String
        if (cur != null) {
            val epLabel = "${I18n.tr("Серия", "Ep.")} ${cur.episodeNumber}"
            title = if (activeTasks.size > 1) {
                "$dlLabel (${activeTasks.size}) • $epLabel"
            } else {
                "$dlLabel • $epLabel"
            }
            val animeTitle = if (I18n.isEn() && !cur.titleEn.isNullOrBlank()) cur.titleEn else cur.titleRu
            val stageTxt = DownloadManager.formatTaskStatus(cur)
            body = "$animeTitle — $stageTxt"
            if (cur.status == DownloadStatus.DOWNLOADING) {
                val pct = when {
                    cur.totalSegments > 0 -> ((cur.completedSegments.toFloat() / cur.totalSegments.toFloat()) * 100f).toInt()
                    cur.totalBytes > 0L -> ((cur.downloadedBytes.toDouble() / cur.totalBytes.toDouble()) * 100.0).toInt()
                    else -> (cur.progress * 100f).toInt()
                }.coerceIn(0, 100)
                builder.setProgress(100, pct, false)
            } else if (cur.status == DownloadStatus.COMPRESSING && cur.compressProgress > 0f) {
                val pct = (cur.compressProgress * 100f).toInt().coerceIn(0, 100)
                builder.setProgress(100, pct, false)
            } else {
                builder.setProgress(0, 0, true)
            }
        } else {
            title = dlLabel
            body = I18n.tr("Подготовка...", "Preparing...")
            builder.setProgress(0, 0, true)
        }

        builder
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setContentIntent(openPi)

        val cancelLabel = I18n.tr("Отмена", "Cancel")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            builder.addAction(
                Notification.Action.Builder(
                    null,
                    cancelLabel,
                    cancelPi
                ).build()
            )
        } else {
            @Suppress("DEPRECATION")
            builder.addAction(0, cancelLabel, cancelPi)
        }
        return builder.build()
    }

    private fun showCompletionNotification(completed: Int, errors: Int) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val openPi = buildOpenDownloadsPendingIntent(this)
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val title: String
        val text: String
        if (errors > 0) {
            title = I18n.tr("Загрузка завершена с ошибками", "Download finished with errors")
            text = I18n.tr(
                "Готово: $completed • Ошибок: $errors",
                "Done: $completed • Errors: $errors"
            )
        } else {
            title = I18n.tr("Загрузка завершена", "Download complete")
            text = I18n.tr(
                "Скачано серий: $completed",
                "Downloaded episodes: $completed"
            )
        }
        builder
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(openPi)
        try {
            nm.notify(NOTIF_ID_COMPLETE, builder.build())
        } catch (t: Throwable) {
            Log.w(TAG, "notify complete failed: ${t.message}")
        }
    }

    private fun isActive(st: DownloadStatus): Boolean =
        st == DownloadStatus.QUEUED ||
            st == DownloadStatus.RESOLVING ||
            st == DownloadStatus.DOWNLOADING ||
            st == DownloadStatus.REMUXING ||
            st == DownloadStatus.COMPRESSING
}
