package com.dawnyew.app

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dawnyew.core.*
import com.dawnyew.presentation.CaptureDraftUi
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.*

@RunWith(AndroidJUnit4::class)
class CaptureTimeEditorDeviceTest {
    @Test fun selectedTimeReplacesBothFieldsAndOnlyAReconfirmedCompleteReadingCanBeSaved() = runBlocking {
        val ui = PersonalityDeviceDriver("capture-time-editor-validation")
        val app = ui.app
        val transaction = CaptureTimeCandidate("2026-10-24", "19:32:15", CaptureTimeSource.TRANSACTION)
        val gallery = CaptureTimeCandidate("2026-10-25", "12:30", CaptureTimeSource.GALLERY)
        val clock = CaptureTimeCandidate(null, "00:00", CaptureTimeSource.SCREEN)
        val future = CaptureTimeCandidate(LocalDate.parse(app.environment.localNow().take(10)).plusDays(2).toString(),
            "19:32", CaptureTimeSource.SCREEN)
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            ui.await { app.controller.ui.value.dataset != null }
            val before = app.repository.snapshot()
            val amount = generateSequence(42137L) { it + 1 }.first {
                !before.hasCaptureAmountMatch(it, transaction.date!!) && !before.hasCaptureAmountMatch(it, gallery.date!!)
            }
            val digest = Sha256.hex(app.environment.id().encodeToByteArray())
            val capture = CaptureDraftUi(amount = Money.format(amount), occurrence = transaction.value,
                direction = Direction.EXPENSE, engineVersion = "ui-fixture", fingerprint = digest,
                timeCandidates = listOf(transaction, gallery, clock, future))
            screen.onActivity { app.controller.beginEditor(before.ledgers.first { !it.archived }.id, capture = capture) }
            val reference = assertNotNull(app.controller.editor.value?.captureTimeReference)
            fun completion(item: CaptureTimeCandidate) = assertNotNull(item.complete(reference))
            fun waitForFields(item: CaptureTimeCandidate) {
                val expected = completion(item).occurrence
                ui.await { app.controller.editor.value?.let { draft ->
                    draft.occurrence == expected && !draft.duplicateCheckPending
                } == true }
                ui.reveal("当前填写  " + expected.replace('T', ' '))
            }
            fun saveButton() = ui.nodes().firstOrNull { it.text?.toString() == "保存账单" }?.let { label ->
                generateSequence(label) { it.parent }.firstOrNull { it.className?.toString() == "android.widget.Button" || it.isClickable }
            }
            fun checkbox(): AccessibilityNodeInfo {
                val text = "我已核对金额、时间、账本和账单类型"
                ui.reveal(text)
                return ui.nodes().filter { it.isVisibleToUser && it.text?.toString() == text }
                    .firstNotNullOf { label -> generateSequence(label) { it.parent }.firstOrNull { it.isCheckable } }
            }
            fun confirm() {
                val box = checkbox()
                assertTrue(box.isEnabled)
                assertTrue(box.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                ui.await { app.controller.editor.value?.confirmed == true }
                ui.awaitUi { saveButton()?.isEnabled == true }
            }
            var optionEdges: Pair<Int, Int>? = null
            fun choose(item: CaptureTimeCandidate) {
                val proposed = completion(item)
                val label = "${item.source.label} · ${proposed.occurrence.replace('T', ' ')}"
                ui.click(label)
                ui.await { app.controller.editor.value?.selectedCaptureTime == item }
                ui.reveal(label)
                fun selectedOption() = ui.nodes()
                    .filter { it.text?.toString() == label || it.contentDescription?.toString() == label }
                    .firstNotNullOfOrNull { text ->
                        generateSequence(text) { it.parent }.firstOrNull {
                            it.className == "android.widget.RadioButton" && (it.isSelected || it.isChecked)
                        }
                    }
                val selected = assertNotNull(selectedOption(), "Missing selected radio option: " +
                    ui.nodes().filter { it.isCheckable || it.text?.contains(item.source.label) == true }
                        .joinToString { "${it.className} ${it.text} checked=${it.isChecked} selected=${it.isSelected} parent=${it.parent?.className}" })
                val row = Rect().also(selected::getBoundsInScreen)
                assertTrue(row.width() > app.resources.displayMetrics.widthPixels / 2)
                val edges = row.left to row.right
                optionEdges?.let { assertEquals(it, edges, "All time choices share the same row boundaries") }
                optionEdges = edges
                waitForFields(item)
                proposed.hint?.let(ui::reveal)
                assertFalse(app.controller.editor.value!!.confirmed)
                ui.awaitUi { saveButton()?.isEnabled == false }
            }
            try {
                ui.reveal("识别到的时间")
                waitForFields(transaction)
                confirm()
                choose(future)
                assertFalse(checkbox().isEnabled)
                choose(gallery)
                assertTrue(checkbox().isEnabled)
                assertEquals(listOf(17..18), app.controller.editor.value!!.generatedTimeRanges)
                choose(clock)
                assertTrue(checkbox().isEnabled)
                assertEquals(reference.take(10), app.controller.editor.value!!.date)
                choose(transaction)
                assertEquals(before.entries.size, app.repository.snapshot().entries.size)
                choose(gallery)
                confirm()
                ui.click("保存账单")
                ui.await { app.repository.state.value?.entries?.any { it.captureFingerprint == digest } == true }
                val saved = app.repository.snapshot().entries.single { it.captureFingerprint == digest }
                assertEquals(completion(gallery).occurrence, saved.occurrence)
                assertEquals(amount, saved.amountMinor)
                assertEquals(OriginKind.OCR, saved.originKind)
            } finally {
                val entry = app.repository.snapshot().entries.singleOrNull { it.captureFingerprint == digest }
                if (entry != null) {
                    for (command in listOf(Command.SoftDelete(entry.id), Command.Purge(entry.id))) {
                        val op = app.environment.id()
                        app.repository.execute(command, op)
                        app.repository.acknowledgeOperation(op)
                    }
                }
            }
        }
    }
}
