package com.dawnyew.app

import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dawnyew.core.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.test.*

/** The original receipt and its independent oracle stay in validation-app storage only. */
internal suspend fun withRefundFixture(app: DawnYewApplication, test: suspend (Uri, JSONObject) -> Unit) {
    check(app.packageName.endsWith(".validation")) { "Refund UI tests require the isolated validation package" }
    val file = File(app.filesDir, "refund-ocr-test/receipt.png")
    val oracle = File(file.parentFile, "expected.json")
    assumeTrue("Supply a local receipt.png and expected.json to the validation app", file.isFile && oracle.isFile)
    val expected = JSONObject(oracle.readText())
    val resolver = app.contentResolver
    val uri = assertNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, "refund-test-${app.environment.id()}.png")
        put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
        put(MediaStore.MediaColumns.IS_PENDING, 1)
    }))
    try {
        assertNotNull(resolver.openOutputStream(uri)).use { output -> file.inputStream().use { it.copyTo(output) } }
        resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        test(uri, expected)
    } finally {
        resolver.delete(uri, null, null)
    }
}

internal fun refundFixtureExpense(state: LedgerState, expected: JSONObject) =
    Command.SaveEntry(ledgerId = state.ledgers.single().id, kind = EntryKind.EXPENSE,
        amountMinor = expected.getLong("amountMinor"),
        categoryId = state.categories.first { it.direction == Direction.EXPENSE }.id,
        occurrence = expected.getString("preferredTime").substringBefore('T') + "T00:00:00", note = "原始交通费")

@RunWith(AndroidJUnit4::class)
class RefundCaptureDeviceTest {
    @Test fun sharedReceiptAllowsReviewWithOrWithoutOriginalExpense() = runBlocking {
        val ui = PersonalityDeviceDriver("refund-receipt")
        val app = ui.app
        withRefundFixture(app) { uri, expected ->
            val amount = Money.format(expected.getLong("amountMinor"))
            val note = listOf("merchant", "product").map { expected.getString(it) }.distinct().joinToString(" · ")
            val activity = ui.instrumentation.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            ui.await { app.session.authorized && app.controller.ui.value.dataset != null }
            val before = app.repository.snapshot()
            fun share() {
                app.startActivity(Intent(app, MainActivity::class.java).setAction(Intent.ACTION_SEND).setType("image/png")
                    .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_GRANT_READ_URI_PERMISSION))
                val end = SystemClock.elapsedRealtime() + 60_000
                while (ui.nodes().none { it.text?.toString() == "选择退款对应的原支出" }) {
                    assertTrue(SystemClock.elapsedRealtime() < end, "The shared screenshot never opened refund review")
                    SystemClock.sleep(100)
                }
                ui.reveal("退款 ¥${amount}　${note}")
            }
            try {
                val empty = DomainEngine(app.environment).initialState()
                app.repository.replace(empty)
                ui.await { app.controller.ui.value.dataset?.datasetId == empty.datasetId }
                share()
                ui.click("取消")
                assertTrue(app.repository.snapshot().entries.isEmpty())
                assertNull(app.controller.editor.value)

                share()
                ui.click("不关联，记为收入")
                ui.await { app.controller.editor.value?.kind == EntryKind.INCOME }
                assertEquals(amount, app.controller.editor.value?.amount)
                assertNull(app.controller.editor.value?.refundParentId)
                assertTrue(app.repository.snapshot().entries.isEmpty())

                val expense = refundFixtureExpense(empty, expected)
                val operation = app.environment.id()
                val parent = app.repository.execute(expense, operation).single()
                app.repository.acknowledgeOperation(operation)
                share()
                val parentLabel = ui.nodes().first { it.text?.contains(expense.note) == true }.text.toString()
                ui.click(parentLabel)
                ui.await { app.controller.editor.value?.refundParentId == parent }
                val draft = assertNotNull(app.controller.editor.value)
                assertEquals(amount, draft.amount)
                assertEquals(note, draft.note)
                assertEquals(expected.getString("preferredTime"), draft.occurrence)
                assertEquals(EntryKind.REFUND, draft.kind)
                assertFalse(draft.confirmed)
                assertEquals(listOf(parent), app.repository.snapshot().entries.map { it.id })
            } finally {
                ui.instrumentation.runOnMainSync { activity.finish() }
                app.repository.replace(before)
            }
        }
    }
}
