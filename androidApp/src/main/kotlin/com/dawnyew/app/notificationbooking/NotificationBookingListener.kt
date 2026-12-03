package com.dawnyew.app.notificationbooking

import android.app.KeyguardManager
import android.app.Notification
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.UserManager
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.content.ContextCompat
import com.dawnyew.app.notifications.PaymentNoticeParser
import com.dawnyew.core.NotificationEvidence
import com.dawnyew.core.NotificationReference
import com.dawnyew.core.NotificationSource
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

interface NotificationBookingHost {
    fun notificationBookingEpoch(): Long?
    fun notificationPendingCount(physicalDataset: String): Int?
    suspend fun ingestNotificationEvidence(epoch: Long, evidence: NotificationEvidence, stillAllowed: () -> Boolean): Boolean
}

class NotificationBookingListener : NotificationListenerService() {
    private val sources by lazy { NotificationBookingSources(this) }
    private val queue by lazy { NotificationEvidenceQueue(applicationContext) }
    private val host get() = application as NotificationBookingHost
    private fun dataset() = storageScope(sources)
    private val grantObserver = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) {
            sources.listenerGranted()
            NotificationBookingSignals.changed()
        }
    }
    private val wakeDelays = longArrayOf(200L, 600L, 1_200L)
    private var wakeAttempt = 0
    private val afterWake = object : Runnable {
        override fun run() {
            if (current !== this@NotificationBookingListener) return
            if (deviceAvailable()) retryActive(this@NotificationBookingListener)
            else if (wakeAttempt < wakeDelays.size) main.postDelayed(this, wakeDelays[wakeAttempt++])
        }
    }
    private val unlock = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            main.removeCallbacks(afterWake)
            if (intent.action == Intent.ACTION_SCREEN_OFF) return
            // A device without a keyguard may never emit USER_PRESENT. Keyguard state can settle after SCREEN_ON.
            wakeAttempt = 0
            afterWake.run()
        }
    }

    override fun onCreate() {
        super.onCreate()
        contentResolver.registerContentObserver(Settings.Secure.getUriFor("enabled_notification_listeners"), false, grantObserver)
        // Each action is an Android protected broadcast. USER_PRESENT is sent by SystemUI's privileged UID.
        ContextCompat.registerReceiver(this, unlock, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }, ContextCompat.RECEIVER_EXPORTED)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        current = this
        NotificationBookingSignals.connection(true)
        if (sources.enabled && sources.anyBound() && sources.listenerGranted()) rescan() else releaseSystemBinding()
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        if (current !== this) return
        detach()
        if (sources.listenerGranted() && sources.enabled && sources.anyBound()) rebind(this)
    }

    override fun onDestroy() {
        val lostBinding = current === this
        detach()
        main.removeCallbacks(afterWake)
        sources.listenerGranted()
        contentResolver.unregisterContentObserver(grantObserver)
        unregisterReceiver(unlock)
        super.onDestroy()
        if (lostBinding) main.post {
            if (current == null && sources.enabled && sources.anyBound() && sources.listenerGranted()) rebind(applicationContext)
        }
    }

    private fun detach() {
        if (current !== this) return
        current = null
        generation.incrementAndGet()
        NotificationBookingSignals.connection(false)
    }

    private fun releaseSystemBinding() {
        if (current !== this) return
        // Settings may have revoked the system's listener token before the queued configuration callback runs.
        // A successful request snoozes the service immediately. A new opt-in must request a fresh binding,
        // even if Android has not destroyed this instance or dispatched onListenerDisconnected yet.
        detach()
        try { requestUnbind() }
        catch (_: SecurityException) { /* The framework has already released this token. */ }
        catch (_: IllegalStateException) { /* Already disconnected. */ }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) { if (sbn != null) accept(sbn) }
    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null || sbn.user != Process.myUserHandle() || sources.pin(sbn.packageName) == null) return
        val profile = profile(sbn) ?: return
        val key = sources.lifecyclePref(sbn.packageName, hashFields(profile, sbn.packageName, sbn.key))
        if (sources.storage.contains(key)) sources.storage.edit().remove(key).apply()
    }

    private fun profile(sbn: StatusBarNotification): String? {
        val serial = getSystemService(UserManager::class.java).getSerialNumberForUser(sbn.user)
        return if (serial >= 0) "android:$serial" else null
    }

    private fun rescan() {
        if (!permitted()) return
        val scopeId = dataset() ?: return
        val ticket = generation.get()
        serial {
            if (!current(ticket, scopeId)) return@serial
            queue.clearOtherDatasets(scopeId)
            // Process queued rows first, including notifications already removed from the system shade.
            for (file in queue.pendingFiles(scopeId).sortedBy { it.lastModified() }) {
                if (!current(ticket, scopeId)) break
                val item = try { queue.read(file) } catch (_: Exception) { continue }
                val binding = sources.match(item.evidence.sourcePackage)
                if (item.dataset != scopeId || binding?.token != item.binding) { file.delete(); continue }
                deliver(item, binding, ticket, fresh = false)
            }
        }
        // Android exposes no per-package active query. Inspect metadata first; extras are read only inside accept after selection.
        val active = try { activeNotifications } catch (_: RuntimeException) { null } ?: return
        val present = active.mapNotNull { sbn ->
            if (sbn.user != Process.myUserHandle() || sources.pin(sbn.packageName) == null) return@mapNotNull null
            profile(sbn)?.let { sources.lifecyclePref(sbn.packageName, hashFields(it, sbn.packageName, sbn.key)) }
        }.toSet()
        sources.forgetInactive(present)
        active.forEach(::accept)
    }

    private fun permitted() = current === this && sources.enabled && sources.listenerGranted()
    private fun current(ticket: Long, scopeId: String) = generation.get() == ticket && permitted() && dataset() == scopeId

    private fun accept(sbn: StatusBarNotification) {
        val pkg = sbn.packageName
        if (pkg == packageName || sbn.opPkg != pkg || sbn.user != Process.myUserHandle() || sources.pin(pkg) == null || !permitted()) return
        val scopeId = dataset() ?: return
        val binding = sources.match(pkg, sbn.uid) ?: return
        if (sbn.postTime < binding.sinceMillis) return
        val profile = profile(sbn) ?: return
        val ticket = generation.get()
        // The posting package, its UID and its current signer set have been checked before accessing any extras.
        val notice = sbn.notification
        val key = hashFields(profile, pkg, sbn.key)
        if (sources.ignoreSummary(pkg, key, sbn.postTime, notice.flags and Notification.FLAG_GROUP_SUMMARY != 0)) {
            sources.observed(pkg, binding, sbn.postTime, false)
            return
        }
        val parsed = try {
            evidence(notice, binding.source, pkg, profile, key, sbn.postTime, binding.sinceMillis)
        } catch (_: RuntimeException) { emptyList() }
        if (!current(ticket, scopeId)) return
        sources.observed(pkg, binding, sbn.postTime, parsed.isNotEmpty())
        if (parsed.isEmpty()) return
        val lifecycleKey = sources.lifecycleKey(pkg, key)
        serial {
            for (normalized in parsed) {
                val entry = if (normalized.messageIdHash != null) normalized else normalized.copy(eventKeyHash = lifecycleKey)
                if (!current(ticket, scopeId) || sources.match(pkg)?.token != binding.token) return@serial
                try {
                    val (admission, file) = queue.add(scopeId, binding.token, entry)
                    when (admission) {
                        NotificationEvidenceQueue.Admission.ALREADY_DELIVERED -> Unit
                        NotificationEvidenceQueue.Admission.FULL -> NotificationBookingAlerts.show(this, scopeId, false, null, full = true)
                        else -> deliver(NotificationEvidenceQueue.Item(file, scopeId, binding.token, entry), binding, ticket,
                            fresh = admission == NotificationEvidenceQueue.Admission.NEW)
                    }
                } catch (error: CancellationException) { throw error }
                catch (_: Exception) { if (current(ticket, scopeId)) NotificationBookingAlerts.show(this, scopeId, false, null) }
            }
        }
    }

    internal fun evidence(
        notice: Notification, source: NotificationSource, pkg: String, profile: String, key: String,
        posted: Long, sinceMillis: Long,
    ): List<NotificationEvidence> {
        val extras = notice.extras ?: return emptyList()
        val wallet = source == NotificationSource.ALIPAY || source == NotificationSource.WECHAT
        // Skip peer conversations using only type/metadata before reading any sender, title or body.
        if (wallet && (notice.category == Notification.CATEGORY_MESSAGE || notice.category == Notification.CATEGORY_SOCIAL ||
                notice.shortcutId != null || extras.containsKey(Notification.EXTRA_CONVERSATION_TITLE) ||
                extras.containsKey(Notification.EXTRA_MESSAGES) || extras.containsKey(Notification.EXTRA_HISTORIC_MESSAGES))) return emptyList()
        fun bounded(value: CharSequence?) = value?.takeIf { it.length <= 4096 }?.toString()
        val title = bounded(extras.getCharSequence(Notification.EXTRA_TITLE))
        fun parse(sender: String?, body: String?, messageId: String?): NotificationEvidence? {
            val parsed = PaymentNoticeParser.parse(source, pkg, sender, body) ?: return null
            val amount = parsed.amountMinor ?: return null
            if (parsed.currency != "CNY") return null
            val reference = if (parsed.referenceNamespace != null && parsed.referenceDigest != null && parsed.referenceAccountScope != null)
                NotificationReference(parsed.issuer, parsed.referenceNamespace, parsed.referenceAccountScope, parsed.referenceDigest, true) else null
            return NotificationEvidence(key, profile, pkg, source, parsed.action, parsed.direction, amount, posted, parsed.occurrence,
                parsed.merchant, parsed.accountTail, reference, messageId, orderPlatform = parsed.orderPlatform,
                orderAccountScope = parsed.orderAccountScope, orderReference = parsed.orderReference)
        }
        @Suppress("DEPRECATION")
        val messages = extras.getParcelableArray(Notification.EXTRA_MESSAGES)
        if (messages != null) {
            // A newly posted conversation can include older messages. The platform decoder reads message text,
            // so inspect only the MessagingStyle bundle's timestamp before handing it any eligible bundles.
            val eligible = messages.takeLast(50).filterIsInstance<Bundle>().filter { bundle ->
                val timestamp = bundle.getLong("time")
                timestamp > 0 && timestamp in sinceMillis..posted
            }
            val occurrences = mutableMapOf<String, Int>()
            return Notification.MessagingStyle.Message.getMessagesFromBundleArray(eligible.toTypedArray()).mapNotNull { message ->
                if (source == NotificationSource.SMS && message.senderPerson == null) return@mapNotNull null
                val sender = if (source == NotificationSource.SMS) bounded(message.senderPerson?.name) ?: title else title
                val body = bounded(message.text) ?: return@mapNotNull null
                val parsed = parse(sender, body, null) ?: return@mapNotNull null
                val identity = hashFields(key, sender.orEmpty(), message.timestamp.toString())
                val ordinal = occurrences.getOrDefault(identity, 0)
                occurrences[identity] = ordinal + 1
                parsed.copy(messageIdHash = hashFields(identity, ordinal.toString()))
            }
        }
        if (wallet) {
            val compact = bounded(extras.getCharSequence(Notification.EXTRA_TEXT))
            val expanded = bounded(extras.getCharSequence(Notification.EXTRA_BIG_TEXT))
            val bigTitle = bounded(extras.getCharSequence(Notification.EXTRA_TITLE_BIG))
            if (listOfNotNull(title, bigTitle, compact, expanded).any(PaymentNoticeParser::unsafeWalletPreview)) return emptyList()
            val generic = if (source == NotificationSource.ALIPAY) "支付宝" else "微信"
            val heading = if (title.isNullOrBlank() || title == generic) bigTitle?.takeIf { it.isNotBlank() } ?: title else title
            val lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            val body = if (lines == null) expanded?.takeIf { it.isNotBlank() } ?: compact else {
                if (lines.size !in 1..12) return emptyList()
                PaymentNoticeParser.walletReceiptLines(lines.map { bounded(it) ?: return emptyList() }) ?: return emptyList()
            }
            val evidence = parse(heading, body, null) ?: return emptyList()
            // Expanded and collapsed views can describe the same receipt, never separate payments.
            if (body != compact) parse(title, compact, null)?.let { small ->
                if (small.action != evidence.action || small.amountMinor != evidence.amountMinor) return emptyList()
            }
            return listOf(evidence)
        }
        val body = bounded(extras.getCharSequence(Notification.EXTRA_BIG_TEXT)) ?: bounded(extras.getCharSequence(Notification.EXTRA_TEXT))
        return listOfNotNull(parse(title, body, null))
    }

    private fun deviceAvailable(): Boolean {
        val keyguard = getSystemService(KeyguardManager::class.java)
        return getSystemService(PowerManager::class.java).isInteractive && !keyguard.isKeyguardLocked && !keyguard.isDeviceLocked
    }

    private suspend fun deliver(item: NotificationEvidenceQueue.Item, binding: NotificationBookingSources.Binding, ticket: Long, fresh: Boolean) {
        fun valid() = current(ticket, item.dataset) && sources.match(item.evidence.sourcePackage)?.token == binding.token
        if (!valid()) return
        val epoch = if (deviceAvailable()) host.notificationBookingEpoch() else null
        if (epoch == null) {
            if (fresh) NotificationBookingAlerts.show(this, item.dataset, true, null)
            return
        }
        fun allowed() = valid() && deviceAvailable() && host.notificationBookingEpoch() == epoch
        val alert = try { host.ingestNotificationEvidence(epoch, item.evidence, ::allowed) }
            catch (error: CancellationException) { throw error }
            catch (_: Exception) { if (fresh && valid()) NotificationBookingAlerts.show(this, item.dataset, true, null); return }
        if (!allowed()) {
            if (fresh && valid()) NotificationBookingAlerts.show(this, item.dataset, true, null)
            return
        }
        queue.delivered(item.file)
        if (valid()) updateSummary(applicationContext, sources, item.dataset, queue, newArrival = alert && fresh)
    }

    companion object {
        private const val DATASET = "physical_dataset"
        private val main = Handler(Looper.getMainLooper())
        private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
        private val lock = Mutex()
        private val generation = AtomicLong()
        @Volatile private var current: NotificationBookingListener? = null
        private fun serial(block: suspend () -> Unit) { worker.launch { lock.withLock { block() } } }
        internal fun storageScope(settings: NotificationBookingSources): String? =
            settings.storage.getString(DATASET, null)?.let { hashFields(it, settings.storage.getString("queue_generation", "").orEmpty()) }
        private fun rebind(context: Context) {
            runCatching { requestRebind(ComponentName(context, NotificationBookingListener::class.java)) }
        }

        internal fun configurationChanged(context: Context) {
            generation.incrementAndGet()
            NotificationBookingSignals.changed()
            main.post {
                val settings = NotificationBookingSources(context)
                if (!settings.enabled || !settings.anyBound() || !settings.listenerGranted()) current?.releaseSystemBinding()
                else current?.rescan() ?: rebind(context)
            }
        }

        fun retryActive(context: Context) {
            val app = context.applicationContext
            main.post {
                val listener = current
                if (listener != null) {
                    listener.rescan()
                    refreshSummary(app)
                } else {
                    val settings = NotificationBookingSources(app)
                    if (settings.enabled && settings.anyBound() && settings.listenerGranted()) rebind(app)
                }
            }
        }
        fun invalidate() { generation.incrementAndGet() }

        fun refreshSummary(context: Context) {
            val app = context.applicationContext
            val settings = NotificationBookingSources(app)
            val scope = storageScope(settings) ?: return
            serial { updateSummary(app, settings, scope, NotificationEvidenceQueue(app), newArrival = false) }
        }

        private fun updateSummary(context: Context, settings: NotificationBookingSources, scope: String, queue: NotificationEvidenceQueue, newArrival: Boolean) {
            if (!settings.enabled || !settings.anyBound() || !settings.listenerGranted() || scope != storageScope(settings)) return
            val physical = settings.storage.getString(DATASET, null) ?: return
            // While any held evidence awaits matching, its contribution to the candidate count is unknown.
            val count = if (queue.pendingFiles(scope).any()) null else (context as NotificationBookingHost).notificationPendingCount(physical)
            if (count == 0) NotificationBookingAlerts.dismiss(context)
            else NotificationBookingAlerts.show(context, scope, newArrival, count, onlyIfShowing = !newArrival)
        }

        fun bindDataset(context: Context, datasetId: String?) {
            val settings = NotificationBookingSources(context)
            settings.listenerGranted()
            if (settings.storage.getString(DATASET, null) == datasetId) return
            clearHeld(context)
            settings.storage.edit().putString(DATASET, datasetId).putLong("dataset_at", System.currentTimeMillis()).apply()
            retryActive(context)
        }

        internal fun clearHeld(context: Context) {
            generation.incrementAndGet()
            val app = context.applicationContext
            val sources = NotificationBookingSources(app)
            val previous = storageScope(sources)
            sources.clearDeliveries()
            sources.storage.edit().putString("queue_generation", java.util.UUID.randomUUID().toString()).apply()
            NotificationBookingAlerts.dismiss(app)
            sources.forgetInactive(emptySet())
            val summaries = sources.storage.all.keys.filter { it.startsWith("summary:") }
            if (summaries.isNotEmpty()) sources.storage.edit().apply { summaries.forEach(::remove) }.apply()
            if (previous != null) serial { NotificationEvidenceQueue(app).clearDataset(previous) }
        }

        internal fun clearSource(context: Context, pkg: String) {
            val app = context.applicationContext
            val sources = NotificationBookingSources(app)
            sources.clearDeliveries(pkg)
            serial { NotificationEvidenceQueue(app).clearSource(pkg, sources.pin(pkg)) }
            val keys = sources.storage.all.keys.filter { it.startsWith("active:$pkg:") || it.startsWith("summary:$pkg:") }
            if (keys.isNotEmpty()) sources.storage.edit().apply { keys.forEach(::remove) }.apply()
            if (!sources.anyBound() || !sources.enabled) NotificationBookingAlerts.dismiss(app)
        }
    }
}
