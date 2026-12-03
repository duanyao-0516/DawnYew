package com.dawnyew.app.capture

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import com.dawnyew.app.DawnYewApplication
import com.dawnyew.app.MainActivity
import com.dawnyew.app.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.ZoneId

internal object DeferredReminders {
    const val CHANNEL_ID = "deferred_order_due"
    const val ACTION_VIEW = "com.dawnyew.action.OPEN_DEFERRED_REMINDER"
    internal const val ALARM = "com.dawnyew.action.DEFERRED_DUE"
    private const val CARD = 1921

    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null)
            manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "待扣订单到期提醒", NotificationManager.IMPORTANCE_DEFAULT))
    }
    private fun store(context: Context) = context.getSharedPreferences("deferred-reminder-index", Context.MODE_PRIVATE)
    private fun read(context: Context, name: String) = store(context).getStringSet(name, emptySet()).orEmpty()
        .mapNotNullTo(mutableSetOf(), DeferredReminderKey::decode)
    private fun alarm(context: Context) = PendingIntent.getBroadcast(context, CARD,
        Intent(context, DeferredReminderReceiver::class.java).setAction(ALARM),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    /** When the ledger is unavailable after process start, use only the last opted-in opaque schedule. */
    suspend fun refresh(app: DawnYewApplication, force: Boolean = false) = withContext(Dispatchers.IO) {
        if (force && app.repository.state.value == null && app.session.authorized &&
            !app.getSystemService(android.app.KeyguardManager::class.java).isDeviceLocked && app.repository.persistedGenerationId() != null) {
            // A payment may have completed immediately before process death. Recheck the live data before alerting.
            try { app.awaitReady() } catch (failure: kotlinx.coroutines.CancellationException) { throw failure }
            catch (_: Exception) { return@withContext }
        }
        reconcile(app, force)
    }

    @Synchronized private fun reconcile(app: DawnYewApplication, force: Boolean) {
        val repository = app.repository
        val previous = read(app, "active")
        val state = repository.state.value
        val generation = repository.activeGenerationId
        val canReadOrders = app.session.authorized && !app.getSystemService(android.app.KeyguardManager::class.java).isDeviceLocked
        val active = when {
            app.startupError.value != null -> emptySet()
            canReadOrders && state != null && generation != null -> state.reminderKeys(generation)
            previous.isEmpty() -> emptySet()
            else -> {
                val physical = repository.persistedGenerationId()
                previous.filterTo(mutableSetOf()) { it.generation == physical }
            }
        }
        if (repository.activeGenerationId != generation || repository.state.value !== state) return
        if (!force && previous == active) return
        val manager = app.getSystemService(NotificationManager::class.java)
        val delivered = read(app, "delivered").intersect(active).toMutableSet()
        val prefs = store(app)
        if (active != previous) {
            (previous - active).forEach { manager.cancel(it.ticket, CARD) }
            prefs.edit().putStringSet("active", active.mapTo(mutableSetOf()) { it.encoded })
                .putStringSet("delivered", delivered.mapTo(mutableSetOf()) { it.encoded }).apply()
        }
        val alarms = app.getSystemService(AlarmManager::class.java)
        if (active.isEmpty()) { alarms.cancel(alarm(app)); return }
        val plan = deferredReminderPlan(active, delivered, System.currentTimeMillis(), ZoneId.systemDefault())
        if (plan.due.isNotEmpty()) {
            ensureChannel(app)
            if (CapturePermissions.hasNotificationRuntimePermission(app) && manager.areNotificationsEnabled() &&
                manager.getNotificationChannel(CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE) {
                for (item in plan.due) {
                    val intent = Intent(app, MainActivity::class.java).setAction(ACTION_VIEW)
                        .setData(Uri.Builder().scheme("dawnyew-reminder").authority("order").appendPath(item.ticket).build())
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    val open = PendingIntent.getActivity(app, CARD, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                    // No identifying financial fields, even in the unlocked shade.
                    val card = NotificationCompat.Builder(app, CHANNEL_ID).setSmallIcon(R.drawable.ic_capture_shortcut)
                        .setContentTitle("待扣订单到期提醒").setContentText("点开核对是否已扣款")
                        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setOnlyAlertOnce(true)
                        .setCategory(NotificationCompat.CATEGORY_REMINDER).setAutoCancel(true).setContentIntent(open).build()
                    try { manager.notify(item.ticket, CARD, card); delivered += item } catch (_: SecurityException) { break }
                }
                prefs.edit().putStringSet("delivered", delivered.mapTo(mutableSetOf()) { it.encoded }).apply()
            }
        }
        val next = plan.next
        if (next == null) alarms.cancel(alarm(app))
        else alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, alarm(app))
    }
    fun ticket(intent: Intent?): String? {
        val uri = intent?.data ?: return null
        if (intent.action != ACTION_VIEW || uri.scheme != "dawnyew-reminder" || uri.authority != "order") return null
        return uri.pathSegments.singleOrNull()?.takeIf { runCatching { java.util.UUID.fromString(it).toString() == it }.getOrDefault(false) }
    }
    fun resolve(app: DawnYewApplication, ticket: String): String? {
        if (!app.session.authorized || app.getSystemService(android.app.KeyguardManager::class.java).isDeviceLocked) return null
        val generation = app.repository.activeGenerationId ?: return null
        val data = app.repository.state.value ?: return null
        val item = read(app, "delivered").firstOrNull { it.ticket == ticket && it.generation == generation } ?: return null
        return item.orderId.takeIf { item in data.reminderKeys(generation) && item.whenDue(ZoneId.systemDefault()) <= System.currentTimeMillis() }
    }
}

class DeferredReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action !in setOf(DeferredReminders.ALARM, Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED,
                Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED)) return
        val work = goAsync()
        val app = context.applicationContext as DawnYewApplication
        app.applicationScope.launch {
            try { DeferredReminders.refresh(app, force = true) }
            finally { work.finish() }
        }
    }
}
