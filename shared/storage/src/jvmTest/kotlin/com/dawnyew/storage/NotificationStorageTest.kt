package com.dawnyew.storage

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.dawnyew.core.*
import kotlinx.coroutines.*
import java.nio.file.Files
import java.util.UUID
import kotlin.test.*

class NotificationStorageTest {
    private val env = object : DomainEnvironment {
        override fun id() = UUID.randomUUID().toString()
        override fun localNow() = "2026-10-26T13:00:00"
        override fun utcNow() = "2026-10-26T05:00:00Z"
        override fun normalize(value: String) = normalizeTextNfc(value)
    }
    private val time = "2026-10-25T11:30:00"
    private val e = NotificationEvidence("a".repeat(64), "android:0", "bank.pay", NotificationSource.BANK,
        NotificationMoneyAction.RECEIPT, Direction.INCOME, 500, 1792857600000, time,
        reference = NotificationReference("银行", "逐笔流水", "b".repeat(64), "c".repeat(64), true))

    @Test fun writerRollbackReplayRestartAndRaceWithCaptureRetainSingleAuthoritativeDecision() = runBlocking {
        val dir = Files.createTempDirectory("notice-ledger").toFile()
        val path = dir.resolve("ledger.db").absolutePath
        var repo = RoomLedgerRepository(createDatabase(path), env)
        try {
            repo.initialize()
            val initial = repo.snapshot()
            fun command(evidence: NotificationEvidence) = Command.Notification(initial.datasetId, NotificationAction.Ingest(evidence))
            var checks = 0
            val stopped = assertFailsWith<DomainException> { repo.ingestNotification(command(e), env.id()) { ++checks < 3 } }
            assertEquals(ErrorCode.LOCKED, stopped.code)
            assertEquals(initial, repo.snapshot())
            val ingestion = async(Dispatchers.Default) { repo.ingestNotification(command(e), env.id()) { true } }
            val capture = async(Dispatchers.Default) { runCatching { repo.execute(Command.RecordCapture(initial.datasetId, 500, Direction.INCOME,
                time, "d".repeat(64), "ocr", time), env.id()) } }
            val id = ingestion.await().single()
            val outcome = capture.await()
            val snapshot = repo.snapshot()
            if (outcome.isSuccess) assertEquals(outcome.getOrThrow(), snapshot.notificationMatches(id).entries.map { it.id })
            else assertEquals(ErrorCode.CONFLICT, (outcome.exceptionOrNull() as DomainException).code)
            val match = repo.findCaptureDuplicates(null, 500, "2026-10-25")
            assertTrue(match.hasSameDayAmount)
            assertEquals(snapshot.contentVersion, match.contentVersion)
            repo.close()
            repo = RoomLedgerRepository(createDatabase(path), env, createIfEmpty = false)
            repo.initialize()
            assertTrue(repo.ingestNotification(command(e.copy(postedAtMillis = e.postedAtMillis + 999)), env.id()) { true }.isEmpty())
            assertEquals(snapshot, repo.snapshot())
            assertEquals(1, repo.ingestNotification(command(e.copy(amountMinor = 505)), env.id()) { true }.size)
            assertEquals(2, repo.snapshot().notificationCandidates.size)
            BundledSQLiteDriver().open(path).use { c ->
                c.prepare("SELECT count(*) FROM notification_reference_claims").use { assertTrue(it.step()); assertEquals(1L, it.getLong(0)) }
            }
        } finally { repo.close(); dir.deleteRecursively() }
        Unit
    }

    @Test fun streamingRoundTripRetainsCandidatesAndRevalidatesTheUniqueReferenceOwner() = runBlocking {
        val dir = Files.createTempDirectory("notice-backup").toFile()
        val path = dir.resolve("restored.db").absolutePath
        val db = createDatabase(path)
        try {
            val a = NotificationCandidate(env.id(), listOf(e), NotificationCandidateStatus.IGNORED)
            val b = NotificationCandidate(env.id(), listOf(e.copy(amountMinor = 520)), separateFrom = listOf(a.id))
            val summary = writeCandidate(db, env.id()) {
                stage(LedgerEntityBatch(ledgers = listOf(Ledger(env.id(), "恢复"))))
                stage(LedgerEntityBatch(notificationCandidates = listOf(b)))
                stage(LedgerEntityBatch(notificationCandidates = listOf(a)))
            }
            assertEquals(2L, summary.counts["notificationCandidates"])
            assertEquals(summary, db.verifyCandidate(summary))
            val restored = mutableListOf<NotificationCandidate>()
            db.exportSnapshot { visit("notificationCandidates") { restored.addAll(it.notificationCandidates) } }
            assertEquals(setOf(a, b), restored.toSet())
            BundledSQLiteDriver().open(path).use { it.execSQL("DELETE FROM notification_reference_claims") }
            assertFailsWith<DomainException> { db.verifyCandidate(summary) }
        } finally { db.close(); dir.deleteRecursively() }
        Unit
    }
}
