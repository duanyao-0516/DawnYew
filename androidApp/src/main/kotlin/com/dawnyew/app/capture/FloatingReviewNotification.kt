package com.dawnyew.app.capture

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.dawnyew.app.DawnYewApplication
import com.dawnyew.app.R
import com.dawnyew.core.Direction
import com.dawnyew.core.Money

/** Each action belongs to the original screenshot and expires with its editable review. */
internal object FloatingReviewNotification {
    const val CHANNEL = "floating-review-alerts"
    const val ID = 1914
    const val PROJECTED_ID = 1918
    const val CONFIRM = "com.dawnyew.action.CONFIRM_REVIEW"
    private const val OPEN = "com.dawnyew.action.OPEN_REVIEW"

    fun ensureChannel(context: Context) {
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "待核对账单提醒", NotificationManager.IMPORTANCE_HIGH))
    }

    fun importance(context: Context): Int {
        val manager = context.getSystemService(NotificationManager::class.java)
        val current = manager.getNotificationChannel(CHANNEL) ?: run {
            ensureChannel(context)
            manager.getNotificationChannel(CHANNEL)
        }
        if (!CapturePermissions.hasNotificationRuntimePermission(context) || !manager.areNotificationsEnabled())
            return NotificationManager.IMPORTANCE_NONE
        return current?.importance ?: NotificationManager.IMPORTANCE_NONE
    }

    fun open(context: Context, review: FloatingCaptureReview) = action(context, review.requestId, OPEN)

    private fun action(context: Context, requestId: String, action: String): PendingIntent {
        val intent = Intent(context, FloatingReviewActionActivity::class.java).setAction(action)
            .setData(Uri.Builder().scheme("dawnyew-review").authority("request").appendPath(requestId).build())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        return PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
    }

    fun show(context: Context, review: FloatingCaptureReview, open: PendingIntent, island: Bundle? = null, notificationId: Int = ID) {
        val remaining = review.expiresAt - SystemClock.elapsedRealtime()
        if (remaining <= 0 || importance(context) == NotificationManager.IMPORTANCE_NONE) return
        val manager = context.getSystemService(NotificationManager::class.java)
        val amount = runCatching { Money.format(Money.parse(review.draft.amount)) }.getOrNull()
        val direction = if (review.draft.isRefund) "退款" else when (review.draft.direction) {
            Direction.EXPENSE -> "支出"
            Direction.INCOME -> "收入"
            null -> null
        }
        val lockEnabled = (context.applicationContext as DawnYewApplication).session.lockEnabled
        val summary = listOfNotNull(direction, amount?.let { "¥$it" }).joinToString(" ")
        val details = listOfNotNull(review.ledgers.find { it.id == review.ledgerId }?.name,
            review.categories.find { it.id == review.categoryId }?.name
                ?: review.draft.direction?.let { review.fallbackCategoryName(review.ledgerId, it) },
            review.draft.occurrence.replace('T', ' ').ifBlank { "交易时间待填写" }).joinToString(" · ")
        val builder = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_capture_shortcut).setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setContentTitle(if (lockEnabled || summary.isEmpty()) "账单待核对" else "待核对 · $summary")
            .setContentIntent(open).setOnlyAlertOnce(true).setTimeoutAfter(remaining)
            .addAction(0, "查看并修改", open)
        if (lockEnabled) builder.setContentText("在 DawnYew 解锁后核对本次账单")
        else {
            builder.setContentText(details).setStyle(NotificationCompat.BigTextStyle().bigText(details))
            if (review.quickConfirmAllowed) builder.addAction(0, "确认$summary", action(context, review.requestId, CONFIRM))
        }
        if (island != null) builder.addExtras(island)
        try { manager.notify(notificationId, builder.build()) } catch (_: SecurityException) { /* The overlay is still usable. */ }
    }

    fun clear(context: Context, id: Int = ID) { context.getSystemService(NotificationManager::class.java).cancel(id) }
}

/** Launching a private Activity from the shade closes it and reveals the live review in place. */
class FloatingReviewActionActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val request = intent.data?.lastPathSegment
        val confirm = intent.action == FloatingReviewNotification.CONFIRM
        if (request == null || (!FloatingCaptureAccessibilityService.handleReviewAction(request, confirm) &&
            !ProjectedCaptureReview.handleReviewAction(request, confirm))) {
            Toast.makeText(this, "账单已变化或核对已结束，请查看当前面板或重新截屏。", Toast.LENGTH_SHORT).show()
        }
        finish()
    }
}
