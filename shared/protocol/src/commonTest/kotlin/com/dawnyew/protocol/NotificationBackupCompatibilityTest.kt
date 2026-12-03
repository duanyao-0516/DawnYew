package com.dawnyew.protocol

import com.dawnyew.core.*
import kotlinx.serialization.json.*
import kotlin.test.*

class NotificationBackupCompatibilityTest {
    private val candidateId = "00000000-0000-4000-8000-000000000002"
    private val candidate = NotificationCandidate(candidateId, listOf(NotificationEvidence(
        "1".repeat(64), "android:0", "example.bank", NotificationSource.BANK, NotificationMoneyAction.RECEIPT,
        Direction.INCOME, 120500L, 1795219200000L, occurrence = "2026-11-21T00:00", merchant = "模拟商户", accountTail = "0123")))
    @Test fun structuredEvidenceRoundTripsWithoutLosingMinutePrecision() {
        val record = NotificationBackupRecord.encode(candidate)
        assertEquals(candidate, NotificationBackupRecord.decode(record))
        assertEquals(listOf(candidate), BackupProtocol.decodeRecords("notificationCandidates", listOf(record)).notificationCandidates)
        val encoded = record.getValue("payload").jsonPrimitive.content
        assertTrue("\"amountMinor\":\"120500\"" in encoded)
        assertTrue("\"postedAtMillis\":\"1795219200000\"" in encoded)
        assertFails { NotificationBackupRecord.decode(JsonObject(record + ("id" to JsonPrimitive("changed")))) }
        val duplicate = encoded.replaceFirst("\"evidence\":", "\"id\":\"spoof\",\"evidence\":")
        assertFails { NotificationBackupRecord.decode(JsonObject(record + ("payload" to JsonPrimitive(duplicate)))) }
    }
    @Test fun onlyV4CanCarryNewScopedOrderIdentity() {
        val source = candidate.evidence.single().copy(source=NotificationSource.ALIPAY, action=NotificationMoneyAction.PAYMENT,
            direction=Direction.EXPENSE, orderPlatform="淘宝", orderAccountScope="a".repeat(64), orderReference="b".repeat(64))
        val scoped = candidate.copy(evidence=listOf(source))
        val row = NotificationBackupRecord.encode(scoped)
        assertEquals(listOf(scoped), BackupProtocol.decodeRecords("notificationCandidates", listOf(row), 4).notificationCandidates)
        assertFails { BackupProtocol.decodeRecords("notificationCandidates", listOf(row), 3) }
        assertFails { BackupProtocol.encodeRecords("notificationCandidates", LedgerEntityBatch(notificationCandidates=listOf(scoped)), 3) }
        assertEquals(listOf(candidate), BackupProtocol.decodeRecords("notificationCandidates", listOf(NotificationBackupRecord.encode(candidate)), 3).notificationCandidates)
    }
    @Test fun v2KeepsItsOriginalTypesAndRestoresWithoutSourceCandidates() {
        val data = LedgerState("00000000-0000-4000-8000-000000000001", ledgers = listOf(Ledger(candidateId, "日常")))
        val current = BackupProtocol.create(data, "2026-11-21T00:00:00Z")
        val v2 = current.copy(formatVersion = 2, records = current.records.filterKeys { it in BackupProtocol.entityTypes(2) }, counts = current.counts.filterKeys { it in BackupProtocol.entityTypes(2) })
        assertTrue(BackupProtocol.restore(v2.copy(sha256 = BackupProtocol.digest(v2))).notificationCandidates.isEmpty())
        assertFails { BackupProtocol.restore(current.copy(formatVersion = 2)) }
    }
}
