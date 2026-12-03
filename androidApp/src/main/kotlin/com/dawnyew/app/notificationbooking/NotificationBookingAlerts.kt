package com.dawnyew.app.notificationbooking

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.dawnyew.app.MainActivity
import com.dawnyew.app.R

object NotificationBookingAlerts {
    const val CHANNEL_ID = "notification-booking-review"
    const val ACTION_OPEN_INBOX = "com.dawnyew.action.REVIEW_NOTIFICATION_BOOKINGS"
    private const val ID = 1932

    fun ensureChannel(context: Context) {
        val channel = NotificationChannel(CHANNEL_ID, "交易通知待核对", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "收到需要核对的支付或银行通知时提醒"
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    fun canAlert(context: Context): Boolean {
        ensureChannel(context)
        return NotificationManagerCompat.from(context).areNotificationsEnabled() &&
            context.getSystemService(NotificationManager::class.java).getNotificationChannel(CHANNEL_ID).importance >= NotificationManager.IMPORTANCE_HIGH
    }

    @Synchronized internal fun show(
        context: Context, scope: String, newArrival: Boolean, pendingCount: Int?,
        onlyIfShowing: Boolean = false, full: Boolean = false,
    ) {
        val sources = NotificationBookingSources(context)
        if (!sources.enabled || !sources.anyBound() || !sources.listenerGranted() || NotificationBookingListener.storageScope(sources) != scope ||
            !NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        val manager = context.getSystemService(NotificationManager::class.java)
        ensureChannel(context)
        val importance = manager.getNotificationChannel(CHANNEL_ID).importance
        if (importance == NotificationManager.IMPORTANCE_NONE) return
        val existing = manager.activeNotifications.firstOrNull { it.id == ID && it.tag == null }
        val content = when {
            full -> "待处理通知已满，请打开 DawnYew 核对。"
            pendingCount != null && pendingCount > 0 -> "有 ${pendingCount} 笔交易待核对，点击查看"
            else -> "打开 DawnYew 核对交易"
        }
        if (onlyIfShowing && (existing == null || existing.notification.extras.getCharSequence(Notification.EXTRA_TEXT) == content)) return
        val clock = NotificationAlertWindow(context.getSharedPreferences("notification_booking_alerts", Context.MODE_PRIVATE))
        val boot = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        val now = SystemClock.elapsedRealtime()
        val wall = System.currentTimeMillis()
        // Commit before asking Android to interrupt: process death between the two operations must not ring twice.
        val strong = newArrival && importance >= NotificationManager.IMPORTANCE_HIGH && clock.elapsed(scope, boot, now, wall) &&
            clock.record(scope, boot, now, wall)
        val open = Intent(context, MainActivity::class.java).setAction(ACTION_OPEN_INBOX)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pending = PendingIntent.getActivity(context, ID, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val redacted = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_capture_shortcut).setContentTitle("交易通知待核对")
            .setContentText("打开 DawnYew 核对交易").build()
        val notice = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_capture_shortcut).setContentTitle("交易通知待核对")
            .setContentText(content).setNumber(pendingCount ?: 0)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(redacted).setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setPriority(NotificationCompat.PRIORITY_HIGH).setSilent(!strong).setOnlyAlertOnce(!strong).setAutoCancel(true)
            .setContentIntent(pending).build()
        try { manager.notify(ID, notice) } catch (_: SecurityException) { }
    }

    @Synchronized fun dismiss(context: Context) { context.getSystemService(NotificationManager::class.java).cancel(ID) }
}
