package com.getajob.tracker.worker

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.getajob.tracker.MainActivity
import com.getajob.tracker.R
import com.getajob.tracker.domain.IncomingJobPost
import com.getajob.tracker.domain.ScanDiagnostics

class ScanNotifier(private val context: Context) {

    fun ensureChannel() {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.notif_channel_scan_name),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = context.getString(R.string.notif_channel_scan_desc)
        }
        manager.createNotificationChannel(channel)
    }

    fun diagnoseDeliveryBlocker(): String? {
        val permGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val appEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled()
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = manager.getNotificationChannel(CHANNEL_ID)
        val channelEnabled = channel == null || channel.importance != NotificationManager.IMPORTANCE_NONE
        return ScanDiagnostics.resolveNotificationBlocker(
            runtimePermissionGranted = permGranted,
            appNotificationsEnabled = appEnabled,
            channelEnabled = channelEnabled
        )
    }

    fun hasNotificationPermission(): Boolean = diagnoseDeliveryBlocker() == null

    fun showBaselineSummary(totalFetched: Int, qualifyingCount: Int, minVacancy: Int): String {
        val blocker = diagnoseDeliveryBlocker()
        if (blocker != null) {
            Log.i("ScanDiag", "event=NOTIF id=$NOTIF_ID_BASELINE style=BIG_TEXT outcome=$blocker")
            return blocker
        }
        ensureChannel()

        val text = "Indexed $totalFetched posts. $qualifyingCount match $minVacancy+ vacancies."
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_job)
            .setContentTitle("Initial Alljobs scan complete")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(launchAppIntent())
            .setAutoCancel(true)
            .build()

        return notifySafely(NOTIF_ID_BASELINE, "BIG_TEXT", qualifyingCount, notification)
    }

    fun showNewQualifyingPosts(posts: List<IncomingJobPost>, minVacancy: Int): String {
        if (posts.isEmpty()) return ScanDiagnostics.NOTIF_SKIPPED_NO_NEW
        val blocker = diagnoseDeliveryBlocker()
        if (blocker != null) {
            Log.i("ScanDiag", "event=NOTIF id=$NOTIF_ID_NEW_POSTS style=INBOX count=${posts.size} outcome=$blocker")
            return blocker
        }
        ensureChannel()

        val uniqueOrgs = posts.map { it.shortName.ifBlank { it.orgName } }.distinct()
        val orgSummary = when (uniqueOrgs.size) {
            0 -> ""
            1 -> uniqueOrgs.first()
            else -> "${uniqueOrgs.first()} & ${uniqueOrgs.size - 1} other${if (uniqueOrgs.size - 1 == 1) "" else "s"}"
        }

        val title = if (posts.size == 1) {
            "1 new post with $minVacancy+ vacancies"
        } else {
            "${posts.size} new posts with $minVacancy+ vacancies — $orgSummary"
        }

        val inboxStyle = NotificationCompat.InboxStyle()
            .setBigContentTitle(title)
        posts.take(7).forEach { post ->
            val org = post.shortName.ifBlank { post.orgName }
            val vac = post.parsedVacancy?.toString() ?: post.rawVacancyText
            inboxStyle.addLine("$org: ${post.postTitle} ($vac posts)")
        }
        if (posts.size > 7) {
            inboxStyle.setSummaryText("+${posts.size - 7} more")
        }

        val firstPost = posts.first()
        val contentText = "${firstPost.shortName}: ${firstPost.postTitle} (${firstPost.parsedVacancy ?: firstPost.rawVacancyText})"
        val tapIntent = if (posts.size == 1) {
            launchPostDetailIntent(firstPost.postPrimaryId)
        } else {
            launchAppIntent(OPEN_DEST_UNSEEN)
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_job)
            .setContentTitle(title)
            .setContentText(contentText)
            .setStyle(inboxStyle)
            .setContentIntent(tapIntent)
            .setAutoCancel(true)
            .build()

        return notifySafely(NOTIF_ID_NEW_POSTS, "INBOX", posts.size, notification)
    }

    fun showDeadlineExtensions(posts: List<IncomingJobPost>): String {
        if (posts.isEmpty()) return ScanDiagnostics.NOTIF_SKIPPED_NO_NEW
        val blocker = diagnoseDeliveryBlocker()
        if (blocker != null) {
            Log.i("ScanDiag", "event=NOTIF id=$NOTIF_ID_DEADLINE_EXTENDED style=INBOX count=${posts.size} outcome=$blocker")
            return blocker
        }
        ensureChannel()

        val title = if (posts.size == 1) {
            "Application deadline extended"
        } else {
            "${posts.size} tracked posts had deadlines extended"
        }
        val inbox = NotificationCompat.InboxStyle().setBigContentTitle(title)
        posts.take(6).forEach { post ->
            inbox.addLine("${post.shortName}: ${post.postTitle}")
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_job)
            .setContentTitle(title)
            .setContentText("${posts.first().shortName}: ${posts.first().postTitle}")
            .setStyle(inbox)
            .setContentIntent(launchAppIntent())
            .setAutoCancel(true)
            .build()

        return notifySafely(NOTIF_ID_DEADLINE_EXTENDED, "INBOX", posts.size, notification)
    }

    fun showScanFailed(status: String): String {
        val blocker = diagnoseDeliveryBlocker()
        if (blocker != null) {
            Log.i("ScanDiag", "event=NOTIF id=$NOTIF_ID_SCAN_FAILED style=BIG_TEXT outcome=$blocker")
            return blocker
        }
        ensureChannel()
        val text = "Scheduled Alljobs scan failed ($status). Will retry automatically."
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle("Daily job scan failed")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(launchAppIntent(OPEN_DEST_HISTORY))
            .setAutoCancel(true)
            .build()
        return notifySafely(NOTIF_ID_SCAN_FAILED, "BIG_TEXT", 0, notification)
    }

    private fun launchPostDetailIntent(postPrimaryId: String): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_POST_ID, postPrimaryId)
        }
        return PendingIntent.getActivity(
            context,
            ("post_$postPrimaryId").hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun launchAppIntent(openDestination: String = OPEN_DEST_UNSEEN): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_DESTINATION, openDestination)
        }
        return PendingIntent.getActivity(
            context,
            openDestination.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun notifySafely(
        id: Int,
        style: String,
        itemCount: Int,
        notification: android.app.Notification
    ): String {
        return try {
            NotificationManagerCompat.from(context).notify(id, notification)
            Log.i("ScanDiag", "event=NOTIF id=$id style=$style count=$itemCount outcome=${ScanDiagnostics.NOTIF_POSTED}")
            ScanDiagnostics.NOTIF_POSTED
        } catch (_: SecurityException) {
            Log.w("ScanDiag", "event=NOTIF id=$id style=$style count=$itemCount outcome=${ScanDiagnostics.NOTIF_SECURITY_EXCEPTION}")
            ScanDiagnostics.NOTIF_SECURITY_EXCEPTION
        }
    }

    companion object {
        const val CHANNEL_ID = "daily_job_scans"
        const val EXTRA_OPEN_DESTINATION = "extra_open_destination"
        const val EXTRA_OPEN_POST_ID = "extra_open_post_id"
        const val OPEN_DEST_UNSEEN = "unseen"
        const val OPEN_DEST_HISTORY = "history"
        const val OPEN_DEST_UPDATES = "updates"
        private const val NOTIF_ID_BASELINE = 1001
        private const val NOTIF_ID_NEW_POSTS = 1002
        private const val NOTIF_ID_DEADLINE_EXTENDED = 1003
        private const val NOTIF_ID_SCAN_FAILED = 1004
    }
}
