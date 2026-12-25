package com.aniliberty.tracker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

/**
 * Restores pending downloads persisted in download_queue.json after device reboot or app update.
 * On Android 15+ (API 35+), dataSync FGS cannot be launched directly from BOOT_COMPLETED, so we
 * display a notification allowing the user to tap and resume immediately.
 */
class DownloadBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }
        I18n.init(context)
        val dm = App.getDownloadManager(context)
        if (!dm.hasPendingQueuedTasks()) {
            return
        }
        val pendingCount = dm.pendingQueuedCount()
        Log.i("LainyDownloadBoot", "Detected $pendingCount pending download(s) after $action")
        if (Build.VERSION.SDK_INT < 35) {
            val started = DownloadForegroundService.startOrUpdate(context)
            if (!started) {
                DownloadForegroundService.showPendingResumeNotification(context, pendingCount)
            }
        } else {
            DownloadForegroundService.showPendingResumeNotification(context, pendingCount)
        }
    }
}
