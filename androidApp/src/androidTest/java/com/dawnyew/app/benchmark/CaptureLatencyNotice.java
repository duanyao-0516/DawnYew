package com.dawnyew.app.benchmark;

import android.app.Notification;
import android.os.Trace;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

/** Independent delivery timestamp for an actionable validation-app notification. Never reads extras. */
public final class CaptureLatencyNotice extends NotificationListenerService {
    @Override public void onNotificationPosted(StatusBarNotification notice) {
        if (!Trace.isEnabled() || notice == null || !"com.dawnyew.app.validation".equals(notice.getPackageName())
                || notice.getId() != 1914) return;
        Notification n = notice.getNotification();
        if (!"floating-review-alerts".equals(n.getChannelId()) || n.contentIntent == null || n.actions == null) return;
        for (Notification.Action action : n.actions) {
            if (action.actionIntent != null && "查看并修改".contentEquals(action.title)) {
                Trace.beginSection("DY.noticeDelivered");
                Trace.endSection();
                return;
            }
        }
    }
}
