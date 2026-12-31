package org.fossify.gallery.receivers

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.fossify.gallery.R
import org.fossify.gallery.helpers.UpdateChecker
import java.io.File

class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val prefs = UpdateChecker.prefs(context)
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED || !prefs.getBoolean(UpdateChecker.RELAUNCH, false)) return
        prefs.edit().remove(UpdateChecker.RELAUNCH).apply()
        File(context.cacheDir, UpdateChecker.APK_NAME).delete()
        relaunch(context)
    }

    private fun relaunch(context: Context) {
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        val manager = context.getSystemService(NotificationManager::class.java)
        val channel = "updates"
        manager.createNotificationChannel(
            NotificationChannel(channel, context.getString(R.string.update_channel), NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(
            context, 0, launch, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        manager.notify(
            UpdateChecker.NOTIFICATION_ID,
            Notification.Builder(context, channel)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(context.getString(R.string.update_done))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
        )
        try {
            context.startActivity(launch)
        } catch (ignored: Exception) {
        }
    }
}
