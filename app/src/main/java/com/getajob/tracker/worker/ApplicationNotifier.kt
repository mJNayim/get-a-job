package com.getajob.tracker.worker

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.getajob.tracker.MainActivity
import com.getajob.tracker.R
import com.getajob.tracker.domain.ApplicationAlertType

class ApplicationNotifier(private val context: Context) {

    fun ensureChannel() {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        // Always call createNotificationChannel so updated name/description apply to existing channels
        // without resetting the user's chosen sound or importance preferences.
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.notif_channel_app_alerts_name),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = context.getString(R.string.notif_channel_app_alerts_desc)
        }
        manager.createNotificationChannel(channel)
    }

    fun hasNotificationPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            NotificationManagerCompat.from(context).areNotificationsEnabled()
        }
    }

    @Suppress("DEPRECATION")
    fun showAlert(
        postPrimaryId: String,
        alertType: ApplicationAlertType,
        orgLabel: String,
        postTitle: String
    ) {
        if (!hasNotificationPermission()) return
        ensureChannel()

        val (title, body) = when (alertType) {
            ApplicationAlertType.FEE_24H,
            ApplicationAlertType.FEE_6H,
            ApplicationAlertType.FEE_1H,
            ApplicationAlertType.EXAM_3H -> return
            ApplicationAlertType.SAVED_48H ->
                "Application deadline in 48h" to "$orgLabel — $postTitle"
            ApplicationAlertType.EXAM_48H ->
                "Exam in 48 hours" to "$orgLabel — $postTitle"
        }

        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            (postPrimaryId.hashCode() xor alertType.ordinal),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()

        val notifId = 2000 + ((postPrimaryId.hashCode() * 31 + alertType.ordinal) and 0x7FFFF)
        try {
            NotificationManagerCompat.from(context).notify(notifId, notification)
        } catch (_: SecurityException) {
            // Permission may have been revoked concurrently.
        }
    }

    companion object {
        const val CHANNEL_ID = "application_alerts"
    }
}
