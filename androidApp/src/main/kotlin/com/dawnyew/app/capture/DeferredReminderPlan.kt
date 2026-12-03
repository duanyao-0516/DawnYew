package com.dawnyew.app.capture

import com.dawnyew.core.LedgerState
import com.dawnyew.core.deferredBalances
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/** The alarm needs only opaque identities and a calendar day. No order amounts or merchant names. */
internal data class DeferredReminderKey(val generation: String, val orderId: String, val date: LocalDate) {
    val encoded: String get() = "$generation|$orderId|$date"
    val ticket: String get() = UUID.nameUUIDFromBytes(encoded.toByteArray(Charsets.UTF_8)).toString()
    fun whenDue(zone: ZoneId): Long = date.atTime(9, 0).atZone(zone).toInstant().toEpochMilli()

    companion object {
        fun decode(value: String): DeferredReminderKey? {
            val parts = value.split('|')
            if (parts.size != 3) return null
            return runCatching {
                require(UUID.fromString(parts[0]).toString() == parts[0] && UUID.fromString(parts[1]).toString() == parts[1])
                DeferredReminderKey(parts[0], parts[1], LocalDate.parse(parts[2]))
            }.getOrNull()
        }
    }
}

internal fun LedgerState.reminderKeys(generation: String): Set<DeferredReminderKey> {
    if (deferredOrders.none { it.remind && it.dueDate != null }) return emptySet()
    val balances = deferredBalances()
    return deferredOrders.mapNotNullTo(mutableSetOf()) { order ->
        val date = order.dueDate
        if (order.remind && date != null && balances.getValue(order.id).remainingMinor > 0)
            DeferredReminderKey(generation, order.id, LocalDate.parse(date)) else null
    }
}

internal data class DeferredReminderPlan(val due: List<DeferredReminderKey>, val next: Long?)
internal fun deferredReminderPlan(active: Set<DeferredReminderKey>, delivered: Set<DeferredReminderKey>,
                                 now: Long, zone: ZoneId): DeferredReminderPlan {
    val waiting = (active - delivered).sortedWith(compareBy({ it.date }, { it.orderId }))
    return DeferredReminderPlan(waiting.takeWhile { it.whenDue(zone) <= now },
        waiting.firstOrNull { it.whenDue(zone) > now }?.whenDue(zone))
}
