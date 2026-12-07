package com.dawnyew.app.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.dawnyew.app.MainActivity
import com.dawnyew.app.R

internal object CaptureNotifications {
    const val WATCHER_ID = 1901
    const val PROJECTION_ID = 1902
    private const val RESULT_ID = 1903
    internal const val SERVICE_CHANNEL = "screenshot-services"
    internal const val RESULT_CHANNEL = "screenshot-review"

    private fun manager(context: Context): NotificationManager = context.getSystemService(NotificationManager::class.java).also {
        it.createNotificationChannel(NotificationChannel(SERVICE_CHANNEL, "截图记账运行状态", NotificationManager.IMPORTANCE_LOW))
        it.createNotificationChannel(NotificationChannel(RESULT_CHANNEL, "截图待核对", NotificationManager.IMPORTANCE_DEFAULT))
    }
    private fun base(context: Context, channel: String) = NotificationCompat.Builder(context, channel)
        .setSmallIcon(R.drawable.ic_capture_shortcut).setVisibility(NotificationCompat.VISIBILITY_SECRET)
        .setOnlyAlertOnce(true).setCategory(NotificationCompat.CATEGORY_SERVICE)

    fun watcherForeground(context: Context): Notification {
        manager(context)
        val stop = PendingIntent.getService(context, WATCHER_ID,
            Intent(context, ScreenshotWatchService::class.java).setAction(ScreenshotWatchService.ACTION_STOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(context, WATCHER_ID, Intent(context, MainActivity::class.java)
            .setAction(AndroidCaptureController.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return base(context, SERVICE_CHANNEL).setContentTitle("自动记账已开启")
            .setContentText("仅识别新系统截图；点此管理，或停止监听")
            .setContentIntent(open).setOngoing(true).addAction(0, "停止", stop).build()
    }
    fun projectionForeground(context: Context): Notification {
        manager(context)
        val stop = PendingIntent.getService(context, PROJECTION_ID,
            Intent(context, ScreenCaptureService::class.java).setAction(ScreenCaptureService.ACTION_STOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return base(context, SERVICE_CHANNEL).setContentTitle("正在截屏记账")
            .setContentText("仅截取一次，完成后立即停止").setOngoing(true).addAction(0, "取消", stop).build()
    }
    fun showResult(context: Context, token: String, result: CaptureRecognition? = null, floating: Boolean = false): Boolean {
        val notifications = manager(context)
        if (!(if (floating) FloatingCaptureNotifications.canNotify(context) else CapturePermissions.hasNotifications(context))) return false
        val intent = CaptureRuntime.reviewIntent(context, token).setData(android.net.Uri.parse("dawnyew-capture://review/$token"))
        val open = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val deferred = result?.deferred
        val matching = result?.reviewLedgerId != null
        val title = when {
            result?.draft?.isRefund == true -> "退款待核对"
            deferred != null -> "订单尚未扣款"
            matching -> "实际扣款待核对"
            else -> "截图已准备好"
        }
        val body = when {
            result?.draft?.isRefund == true -> "点击核对退款，可关联原支出或记为收入"
            deferred != null -> deferred.expectedMinor?.takeIf { (context.applicationContext as? com.dawnyew.app.DawnYewApplication)?.session?.lockEnabled == false }?.let { "预计 ¥${com.dawnyew.core.Money.format(it)}，可跟踪订单并设置到期提醒" }
                ?: "请核对预计扣款金额，选择是否跟踪订单"
            matching -> "请选择对应的待扣订单，或确认为另一笔消费"
            else -> "点击在本机识别、核对账单，确认后保存"
        }
        val card = base(context, if (floating) FloatingCaptureNotifications.CHANNEL else RESULT_CHANNEL)
            .setContentTitle(title).setContentText(body).setContentIntent(open).setAutoCancel(true)
            .setTimeoutAfter(120_000).setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
        if (deferred != null || matching) card.addAction(0, if (matching) "核对扣款" else "跟踪这笔订单", open)
        notifications.notify(token, RESULT_ID, card.build())
        return true
    }
    fun dismissResult(context: Context, token: String) { context.getSystemService(NotificationManager::class.java).cancel(token, RESULT_ID) }
}
