package com.dawnyew.app.capture

import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class DeferredReminderPlanTest {
    private val first = DeferredReminderKey("generation-a", "order-1", LocalDate.parse("2026-12-02"))
    private val later = first.copy(orderId = "order-2", date = first.date.plusDays(1))
    @Test fun sameDayIsDeliveredOnceAndNextDateAndPhysicalStoreHaveSeparateTickets() {
        val zone = ZoneId.of("Asia/Shanghai")
        val start = first.whenDue(zone)
        assertTrue(deferredReminderPlan(setOf(first, later), emptySet(), start - 1, zone).due.isEmpty())
        val ready = deferredReminderPlan(setOf(first, later), emptySet(), start, zone)
        assertEquals(listOf(first), ready.due)
        assertEquals(later.whenDue(zone), ready.next)
        assertTrue(deferredReminderPlan(setOf(first), setOf(first), start, zone).due.isEmpty())
        assertNotEquals(first.ticket, first.copy(generation = "generation-b").ticket)
        assertNotEquals(first.ticket, first.copy(date = later.date).ticket)
    }
    @Test fun dayFollowsLocalTimezoneAndExpiredDisabledOrSettledOrdersAreNotRescheduled() {
        val local = ZoneId.of("America/New_York")
        val due = first.whenDue(local)
        assertNotEquals(due, first.whenDue(ZoneId.of("UTC")))
        assertEquals(9, java.time.Instant.ofEpochMilli(due).atZone(local).hour)
        val plan = deferredReminderPlan(emptySet(), setOf(first), due + 1, local)
        assertTrue(plan.due.isEmpty()); assertNull(plan.next)
    }
}
