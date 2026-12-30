package org.fossify.gallery.receivers

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.widget.Toast
import org.fossify.gallery.R
import org.fossify.gallery.helpers.UpdateChecker

class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val prefs = UpdateChecker.prefs(context)
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            if (prefs.getBoolean(UpdateChecker.RELAUNCH, false)) {
                prefs.edit().remove(UpdateChecker.RELAUNCH).apply()
                relaunch(context)
            }
            return
        }

        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }

            PackageInstaller.STATUS_SUCCESS -> Unit
            else -> {
                prefs.edit().remove(UpdateChecker.RELAUNCH).apply()
                if (status != PackageInstaller.STATUS_FAILURE_ABORTED) {
                    val error = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                        ?: context.getString(R.string.update_failed)
                    Toast.makeText(context, error, Toast.LENGTH_LONG).show()
                }
            }
        }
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
