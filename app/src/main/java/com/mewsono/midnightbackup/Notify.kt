package com.mewsono.midnightbackup

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat

/** Subtle (low-importance) completion/failure notifications. Never throws. */
object Notify {

    private const val CHANNEL_ID = "backup_status"
    private const val ID_SUCCESS = 1001
    private const val ID_FAILURE = 1002

    fun show(context: Context, title: String, text: String, success: Boolean) {
        try {
            if (Build.VERSION.SDK_INT >= 33 &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return
            }

            val manager =
                context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= 26) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        "Backup status",
                        NotificationManager.IMPORTANCE_LOW
                    )
                )
            }

            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pendingIntent = PendingIntent.getActivity(
                context, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(
                    if (success) android.R.drawable.stat_sys_upload_done
                    else android.R.drawable.stat_sys_warning
                )
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .build()

            manager.notify(if (success) ID_SUCCESS else ID_FAILURE, notification)
        } catch (e: Exception) {
            // Notifications are best-effort only.
        }
    }
}
