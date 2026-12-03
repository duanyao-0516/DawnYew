package com.dawnyew.platform.files

import com.dawnyew.core.*
import com.dawnyew.platform.crypto.BackupCrypto
import com.dawnyew.protocol.BackupProtocol
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import kotlin.test.*

class DeferredEncryptedBackupTest {
    private fun id(i: Int) = "00000000-0000-4000-8000-" + i.toString().padStart(12, '0')
    private fun password() = "local-recovery-测试".toCharArray()

    @Test fun encryptedOrderAndLinkRestoreWithMonthEndThenRejectAlterationAndLegacySmuggling() = runBlocking {
        val dir = Files.createTempDirectory("deferred-encrypted").toFile()
        try {
            val utc = "2026-12-01T00:00:00Z"
            val ledger = Ledger(id(1), "测试")
            val category = Category(id(2), ledger.id, Direction.EXPENSE, "餐饮")
            val entry = Entry(id(3), ledger.id, EntryKind.EXPENSE, 2000, category.id, "2026-12-01T01:02:03",
                createdAt=utc, updatedAt=utc, creationOperationId=id(4))
            val order = DeferredOrder(id(5), ledger.id, 2586, "2026-11-27", dueDate="2026-12-02", remind=true)
            val link = DeferredPaymentLink(order.id, entry.id, finish=true)
            val state = LedgerState(id(6), ledgers=listOf(ledger), categories=listOf(category), entries=listOf(entry),
                deferredOrders=listOf(order), deferredLinks=listOf(link))
            val document = BackupProtocol.create(state, utc)
            val plain = ByteArrayOutputStream().also { JsonStreamCodec.write(document, it) }.toByteArray()
            val crypto = BackupCrypto(dir)
            val sealed = ByteArrayOutputStream().also { crypto.encrypt(plain.inputStream(), it, password()) }.toByteArray()
            val opened = ByteArrayOutputStream().also { crypto.decrypt(sealed.inputStream(), it, password()) }.toByteArray()
            val read = BackupProtocol.restore(JsonStreamCodec.read(opened.inputStream()))
            assertEquals(state, read)
            assertEquals(2586L, read.deferredBalance(order.id, "2026-11-30").remainingMinor)
            assertEquals(0L, read.deferredBalance(order.id, "2026-12-01").remainingMinor)
            JsonStreamCodec.prepare(opened.inputStream(), dir).use { prepared ->
                assertEquals(4, prepared.metadata.formatVersion)
                prepared.visit("deferredOrders") { assertEquals(listOf(order), BackupProtocol.decodeRecords("deferredOrders", it).deferredOrders) }
                prepared.visit("deferredLinks") { assertEquals(listOf(link), BackupProtocol.decodeRecords("deferredLinks", it).deferredLinks) }
            }
            sealed[sealed.lastIndex] = (sealed.last().toInt() xor 1).toByte()
            val output = ByteArrayOutputStream()
            assertFails { crypto.decrypt(sealed.inputStream(), output, password()) }
            assertEquals(0, output.size())
            assertFails { BackupProtocol.restore(document.copy(formatVersion=3)) }
            assertFails { BackupProtocol.create(state.copy(deferredLinks=listOf(link.copy(entryId=id(9)))), utc) }
        } finally { dir.deleteRecursively() }
        Unit
    }
}
