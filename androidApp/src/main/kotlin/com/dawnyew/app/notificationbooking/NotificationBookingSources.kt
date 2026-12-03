package com.dawnyew.app.notificationbooking

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import android.provider.Telephony
import com.dawnyew.core.NotificationSource
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class NotificationSourceChoice(
    val packageName: String, val label: String, val kind: NotificationSource,
    val signingSha256: List<String>, val pinnedSha256: List<String>,
    val installed: Boolean, val selected: Boolean, val verified: Boolean,
    val lastDelivery: SourceDelivery? = null,
)

/** Only the system post time and whether structured transaction fields were recognized. */
data class SourceDelivery(val postedMillis: Long, val recognized: Boolean)

internal fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
    val hex = (it.toInt() and 255).toString(16)
    if (hex.length == 1) "0$hex" else hex
}

internal fun hashFields(vararg fields: String): String = sha256(fields.joinToString("") { "${it.length}:$it" }.toByteArray())

object NotificationBookingSignals {
    private val revisions = MutableStateFlow(0L)
    private val connection = MutableStateFlow(false)
    val revision: StateFlow<Long> = revisions.asStateFlow()
    val connected: StateFlow<Boolean> = connection.asStateFlow()
    internal fun changed() = revisions.update { it + 1 }
    internal fun connection(value: Boolean) { connection.value = value; changed() }
}

class NotificationBookingSources(context: Context) {
    private val app = context.applicationContext
    internal val storage = app.getSharedPreferences("notification_booking_sources", Context.MODE_PRIVATE)
    private val component = ComponentName(app, NotificationBookingListener::class.java)
    val enabled get() = storage.getBoolean("enabled", false)

    fun listenerGranted(): Boolean {
        val granted = app.getSystemService(NotificationManager::class.java).isNotificationListenerAccessGranted(component)
        val revoked = synchronized(grantLock) {
            val previous = storage.getBoolean("listener_granted", false)
            if (previous == granted) return@synchronized false
            storage.edit().putBoolean("listener_granted", granted).putLong("grant_at", System.currentTimeMillis()).apply()
            !granted
        }
        if (revoked) NotificationBookingListener.clearHeld(app)
        return granted
    }

    fun listenerSettingsIntent(): Intent {
        val detail = Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
            .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, component.flattenToString())
        return if (detail.resolveActivity(app.packageManager) != null) detail else Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
    }

    internal fun pin(packageName: String): String? = storage.getString(PREFIX + packageName, null)
    internal fun lastDelivery(pkg: String): SourceDelivery? {
        val posted = storage.getLong("delivery:time:$pkg", 0L)
        return if (posted == 0L) null else SourceDelivery(posted, storage.getBoolean("delivery:recognized:$pkg", false))
    }

    internal fun observed(pkg: String, binding: Binding, posted: Long, recognized: Boolean) {
        if (posted <= 0L || posted < binding.sinceMillis) return
        synchronized(grantLock) {
            if (!enabled || pin(pkg) != binding.token || !storage.getBoolean("listener_granted", false)) return
            val previous = lastDelivery(pkg)
            if (previous != null && (previous.postedMillis > posted ||
                    previous.postedMillis == posted && (previous.recognized || !recognized))) return
            storage.edit().putLong("delivery:time:$pkg", posted).putBoolean("delivery:recognized:$pkg", recognized).apply()
        }
        NotificationBookingSignals.changed()
    }

    internal fun clearDeliveries(pkg: String? = null) {
        synchronized(grantLock) {
            val keys = if (pkg == null) storage.all.keys.filter { it.startsWith("delivery:") }
                else listOf("delivery:time:$pkg", "delivery:recognized:$pkg")
            if (keys.isNotEmpty()) storage.edit().apply { keys.forEach(::remove) }.apply()
        }
    }
    internal fun anyBound(): Boolean = storage.all.keys.any { it.startsWith(PREFIX) }
    internal fun defaultSms(): String? = Telephony.Sms.getDefaultSmsPackage(app)
    internal fun lifecycleKey(pkg: String, keyHash: String): String {
        val key = lifecyclePref(pkg, keyHash)
        val lifetime = storage.getString(key, null) ?: UUID.randomUUID().toString().also {
            storage.edit().putString(key, it).apply()
        }
        return hashFields(keyHash, lifetime)
    }
    internal fun lifecyclePref(pkg: String, keyHash: String) = "active:$pkg:$keyHash"
    internal fun ignoreSummary(pkg: String, keyHash: String, posted: Long, isSummary: Boolean): Boolean {
        val key = "summary:$pkg:$keyHash"
        if (storage.getLong(key, -1L) == posted) return true
        if (!isSummary) return false
        // Android may move an app's summary into its own aggregate and clear FLAG_GROUP_SUMMARY on the same post.
        val older = storage.all.filterKeys { it.startsWith("summary:") }.entries.sortedBy { it.value as? Long ?: 0L }
        storage.edit().apply {
            older.take((older.size - 255).coerceAtLeast(0)).forEach { remove(it.key) }
            putLong(key, posted)
        }.apply()
        return true
    }
    internal fun forgetInactive(active: Set<String>) {
        val stale = storage.all.keys.filter { it.startsWith("active:") && it !in active }
        if (stale.isNotEmpty()) storage.edit().apply { stale.forEach(::remove) }.apply()
    }

    private fun kind(pkg: String, sms: String?): NotificationSource? = when (pkg) {
        "com.eg.android.AlipayGphone" -> NotificationSource.ALIPAY
        "com.tencent.mm" -> NotificationSource.WECHAT
        in BankNotificationPackages.names -> NotificationSource.BANK
        sms -> NotificationSource.SMS
        else -> null
    }

    private fun installed(pkg: String): Pair<Int, List<String>>? = try {
        @Suppress("DEPRECATION")
        val info = app.packageManager.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
        // Pin all current signers, not the historical lineage. A rotation requires explicit reconfirmation.
        val signers = info.signingInfo?.apkContentsSigners.orEmpty().map { sha256(it.toByteArray()) }.distinct().sorted()
        val application = info.applicationInfo
        if (application == null || signers.isEmpty()) null else application.uid to signers
    } catch (_: PackageManager.NameNotFoundException) { null } catch (_: SecurityException) { null }

    internal data class Binding(val source: NotificationSource, val token: String, val sinceMillis: Long)

    internal fun match(pkg: String, uid: Int? = null): Binding? {
        val saved = pin(pkg) ?: return null
        val source = kind(pkg, if (saved.startsWith("SMS|")) defaultSms() else null) ?: return null
        val identity = installed(pkg) ?: return null
        if (uid != null && uid != identity.first) return null
        val fields = saved.split('|')
        if (fields.size != 3 || fields[0] != source.name || fields[2] != identity.second.joinToString(",")) return null
        return Binding(source, saved, maxOf(storage.getLong("enabled_at", 0L), storage.getLong("bound_at:$pkg", 0L),
            storage.getLong("dataset_at", 0L), storage.getLong("grant_at", 0L)))
    }

    fun choices(): List<NotificationSourceChoice> {
        val sms = defaultSms()
        val packages = linkedSetOf("com.eg.android.AlipayGphone", "com.tencent.mm")
        packages.addAll(BankNotificationPackages.names.keys)
        sms?.let(packages::add)
        storage.all.keys.filter { it.startsWith(PREFIX) }.forEach { packages.add(it.removePrefix(PREFIX)) }
        return packages.mapNotNull { pkg ->
            val saved = pin(pkg)?.split('|')
            val current = installed(pkg)
            val currentKind = kind(pkg, sms)
            if (current == null && saved == null && currentKind != NotificationSource.ALIPAY && currentKind != NotificationSource.WECHAT)
                return@mapNotNull null
            val source = currentKind ?: saved?.firstOrNull()?.let { runCatching { NotificationSource.valueOf(it) }.getOrNull() }
                ?: return@mapNotNull null
            val label = when (source) {
                NotificationSource.ALIPAY -> "支付宝"
                NotificationSource.WECHAT -> "微信"
                NotificationSource.BANK -> BankNotificationPackages.issuerName(pkg) ?: pkg
                NotificationSource.SMS -> if (sms == pkg) "系统默认短信应用" else "曾选短信应用"
            }
            val pins = saved?.getOrNull(2)?.split(',').orEmpty()
            NotificationSourceChoice(pkg, label, source, current?.second.orEmpty(), pins, current != null, saved != null,
                currentKind == source && saved?.getOrNull(0) == source.name && current != null && pins == current.second, lastDelivery(pkg))
        }
    }

    fun setEnabled(value: Boolean) {
        if (enabled == value) return
        storage.edit().putBoolean("enabled", value).putLong("enabled_at", System.currentTimeMillis()).apply()
        if (!value) NotificationBookingListener.clearHeld(app)
        NotificationBookingListener.configurationChanged(app)
    }

    fun bind(choice: NotificationSourceChoice): Boolean {
        val pkg = choice.packageName
        if (kind(pkg, defaultSms()) != choice.kind) return false
        val identity = installed(pkg) ?: return false
        if (identity.second != choice.signingSha256) return false
        if (match(pkg) != null) return true
        val pin = "${choice.kind.name}|${UUID.randomUUID()}|${identity.second.joinToString(",")}"
        storage.edit().putString(PREFIX + pkg, pin).putLong("bound_at:$pkg", System.currentTimeMillis()).apply()
        NotificationBookingListener.clearSource(app, pkg)
        NotificationBookingListener.configurationChanged(app)
        return true
    }

    fun remove(packageName: String) {
        if (pin(packageName) == null) return
        storage.edit().remove(PREFIX + packageName).remove("bound_at:$packageName").apply()
        NotificationBookingListener.clearSource(app, packageName)
        NotificationBookingListener.configurationChanged(app)
    }

    companion object {
        private const val PREFIX = "source:"
        private val grantLock = Any()
    }
}
