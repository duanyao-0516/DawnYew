package com.dawnyew.storage

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.dawnyew.core.*
import kotlinx.coroutines.*
import java.nio.file.Files
import java.util.UUID
import kotlin.test.*

class DeferredStorageTest {
    private val env = object : DomainEnvironment {
        override fun id() = UUID.randomUUID().toString()
        override fun localNow() = "2026-12-20T12:00:00"
        override fun utcNow() = "2026-12-20T04:00:00Z"
        override fun normalize(value: String) = normalizeTextNfc(value)
    }
    @Test fun competingWritersAndRestartMaintainExactlyOneDeductionAndLink() = runBlocking {
        val dir = Files.createTempDirectory("deferred-writers").toFile()
        val path = dir.resolve("ledger.db").absolutePath
        var db = createDatabase(path)
        var repo = RoomLedgerRepository(db, env)
        try {
            repo.initialize()
            val initial = repo.snapshot()
            val order = DeferredOrder(env.id(), initial.ledgers.first().id, 2586, "2026-11-20", fingerprint="b".repeat(64))
            repo.execute(Command.Deferred(initial.datasetId, DeferredAction.Track(order)), env.id(), initial.contentVersion)
            val version = repo.snapshot().contentVersion
            val expense = Command.SaveEntry(ledgerId=order.ledgerId, kind=EntryKind.EXPENSE, amountMinor=2000,
                categoryId=initial.categories.first().id, occurrence="2026-12-03T12:00:00", note="")
            val cmd = Command.WithDeferredSettlement(initial.datasetId, order.id, expense, finish=true)
            val outcomes = coroutineScope { (1..2).map { async(Dispatchers.Default) {
                runCatching { repo.execute(cmd, env.id(), version) }
            } }.awaitAll() }
            assertEquals(1,outcomes.count { it.isSuccess })
            assertEquals(ErrorCode.CONFLICT, (outcomes.single { it.isFailure }.exceptionOrNull() as DomainException).code)
            val saved = repo.snapshot()
            assertEquals(2000L, saved.entries.single().amountMinor)
            assertEquals(saved.entries.single().id, saved.deferredLinks.single().entryId)
            repo.close()
            db = createDatabase(path)
            repo = RoomLedgerRepository(db, env)
            repo.initialize()
            assertEquals(saved, repo.snapshot())
            val restoredDb = createDatabase(dir.resolve("restore.db").absolutePath)
            try {
                val summary = db.exportSnapshot {
                    val source = this
                    writeCandidate(restoredDb, datasetId) {
                        // Deferred foreign keys permit fully arbitrary input order.
                        for (type in source.counts.keys.reversed()) source.visit(type, ::stage)
                    }
                }
                restoredDb.verifyCandidate(summary)
                restoredDb.exportSnapshot { visit("deferredLinks") { assertEquals(saved.deferredLinks, it.deferredLinks) } }
                BundledSQLiteDriver().open(dir.resolve("restore.db").absolutePath).use { c ->
                    c.execSQL("UPDATE entries SET occurrence='2026-11-01T12:00:00',payload=json_set(payload,'$.occurrence','2026-11-01T12:00:00')")
                }
                assertFailsWith<DomainException> { restoredDb.verifyCandidate() }
            } finally { restoredDb.close() }
        } finally { repo.close(); dir.deleteRecursively() }
        Unit
    }
}
