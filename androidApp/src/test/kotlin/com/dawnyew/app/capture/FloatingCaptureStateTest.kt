package com.dawnyew.app.capture

import com.dawnyew.core.CaptureCategoryHint
import com.dawnyew.core.CaptureTimeCandidate
import com.dawnyew.core.CaptureTimeSource
import com.dawnyew.core.Ledger
import com.dawnyew.core.Category
import com.dawnyew.core.Direction
import com.dawnyew.core.Entry
import com.dawnyew.core.EntryKind
import com.dawnyew.core.LedgerState
import com.dawnyew.core.OcrPoint
import com.dawnyew.core.OcrResult
import com.dawnyew.core.OcrTextBlock
import com.dawnyew.presentation.CaptureDraftUi
import com.dawnyew.presentation.FloatingBallStyle
import com.dawnyew.presentation.FloatingWindowState
import com.dawnyew.platform.ocr.CaptureDisposition
import com.dawnyew.platform.ocr.PaymentCaptureCandidate
import com.dawnyew.platform.ocr.PaymentScreenshotParser
import org.junit.Test
import kotlin.test.*

class FloatingCaptureStateTest {
    @Test fun dockExposureIsMeasuredAcrossTheStickerWithASafeEdgeTarget() {
        val style = FloatingBallStyle()
        assertEquals(.5f, style.visibleFraction)
        assertEquals(.25f, style.copy(visibleFraction = -1f).bounded().visibleFraction)
        assertEquals(1f, style.copy(visibleFraction = 2f).bounded().visibleFraction)
        assertEquals(.5f, style.copy(visibleFraction = Float.NaN).bounded().visibleFraction)
        for (diameter in listOf(8, 24, 48)) for (fraction in listOf(.25f, .5f, .75f, 1f)) {
            val geometry = FloatingBallGeometry.dock(48, diameter, fraction)
            assertTrue(geometry.inputWidth in 24..48)
            val rightStart = geometry.contentOffset(48, onRight = true) + (48 - diameter) / 2
            val leftEnd = geometry.contentOffset(48, onRight = false) + (48 - diameter) / 2 + diameter
            assertEquals(diameter * fraction, (geometry.inputWidth - rightStart).toFloat())
            assertEquals(diameter * fraction, leftEnd.toFloat())
        }
    }
    @Test fun committedTransparentFrameOnlyFallsBackAfterGraceAndOnlyOnce() {
        val scheduled = mutableMapOf<Runnable, Long>()
        var delivered = 0
        val frame = FloatingFramePresentation({ task, delay -> scheduled[task] = delay }, { scheduled.remove(it) }) { delivered++ }
        assertTrue(scheduled.isEmpty())
        frame.committed()
        frame.committed()
        val (task, delay) = scheduled.entries.single()
        assertEquals(120L, delay)
        assertEquals(0, delivered)
        task.run()
        frame.presented()
        frame.committed()
        assertTrue(scheduled.isEmpty())
        assertEquals(1, delivered)
    }

    @Test fun presentationBeatsGraceAndDetachedFrameCannotReleaseItsReplacement() {
        val scheduled = mutableSetOf<Runnable>()
        val delivered = mutableListOf<Int>()
        fun frame(id: Int) = FloatingFramePresentation({ task, _ -> scheduled.add(task) },
            { scheduled.remove(it) }) { delivered.add(id) }
        val old = frame(1)
        old.committed()
        val oldTimer = scheduled.single()
        old.cancel()
        val current = frame(2)
        old.presented()
        oldTimer.run()
        assertTrue(delivered.isEmpty())
        assertTrue(scheduled.isEmpty())
        current.presented()
        current.committed()
        assertTrue(scheduled.isEmpty())
        val last = frame(3)
        last.committed()
        val lastTimer = scheduled.single()
        last.presented()
        lastTimer.run()
        assertTrue(scheduled.isEmpty())
        assertEquals(listOf(2, 3), delivered)
    }

    @Test fun stalledReplacementKeepsRetryingAndResetsAfterAHealthyFrame() {
        val retry = FloatingWindowRetry()
        assertTrue(retry.shouldReplace(1_000))
        assertFalse(retry.shouldReplace(1_001))
        assertTrue(retry.shouldReplace(2_000))
        assertFalse(retry.shouldReplace(3_000))
        assertTrue(retry.shouldReplace(4_000))
        assertTrue(retry.shouldReplace(8_000))
        assertTrue(retry.shouldReplace(16_000))
        retry.reset()
        assertTrue(retry.shouldReplace(16_001))
    }

    @Test fun onlySustainedFullscreenHidesTheBallAndExitingRestoresItImmediately() {
        val fullscreen = FloatingFullscreenHysteresis()
        assertFalse(fullscreen.hidden(true, 1_000))
        assertFalse(fullscreen.hidden(false, 1_280))
        assertFalse(fullscreen.hidden(true, 2_000))
        assertEquals(100L, fullscreen.nextCheckIn(2_300))
        assertTrue(fullscreen.hidden(true, 2_400))
        assertFalse(fullscreen.hidden(false, 2_410))
        assertEquals(1_000L, fullscreen.nextCheckIn(2_410))
    }

    @Test fun staleCaptureContextReleasesOnlyItsOwnGateAndAllowsAnImmediateRetry() {
        val gate = FloatingCaptureRequestGate()
        val first = assertNotNull(gate.begin())
        val discarded = mutableListOf<Long>()
        val finish: (Long) -> Unit = { discarded.add(it); gate.finish(it) }
        assertFalse(gate.deliverable(first, false, finish))
        val next = assertNotNull(gate.begin())
        assertFalse(gate.deliverable(first, false, finish))
        assertTrue(gate.deliverable(next, true, finish))
        assertEquals(listOf(first), discarded)
        assertTrue(gate.isCurrent(next))
    }

    @Test fun halfBallRequiresTwoDistinctTapsUnlessOneTapIsSelected() {
        val ball = FloatingBallInteraction()
        ball.down()
        assertEquals(BallRelease.TAP, ball.up())
        assertEquals(BallTap.EXPAND, ball.click(expandFirst = true))
        assertTrue(ball.expanded)
        assertEquals(BallRelease.NONE, ball.up())
        ball.down()
        assertFalse(ball.collapseIfIdle())
        assertEquals(BallRelease.TAP, ball.up())
        assertEquals(BallTap.CAPTURE, ball.click(expandFirst = true))
        assertFalse(ball.expanded)
        assertEquals(BallTap.CAPTURE, ball.click(expandFirst = false))
    }

    @Test fun draggingCancellationAndOutsideTouchesNeverTurnIntoASecondTap() {
        val ball = FloatingBallInteraction()
        assertEquals(BallTap.EXPAND, ball.click(expandFirst = true))
        assertTrue(ball.collapseIfIdle())
        assertFalse(ball.collapseIfIdle())
        ball.down()
        assertTrue(ball.startDrag())
        assertFalse(ball.startDrag())
        assertEquals(BallTap.NONE, ball.click(expandFirst = true))
        assertEquals(BallRelease.DROP, ball.up())
        assertEquals(BallRelease.NONE, ball.up())
        ball.click(expandFirst = true)
        ball.down()
        ball.reset()
        assertEquals(BallRelease.NONE, ball.up())
        assertEquals(BallTap.EXPAND, ball.click(expandFirst = true))
    }

    @Test fun expandedLeftBallDragUsesTheFullTouchWindowAsItsOrigin() {
        val start = FloatingBallPosition(0, 150)
        assertEquals(FloatingBallPosition(20, 155), FloatingBallGeometry.dragPosition(start, false, 20, 5, 48,
            0, 0, 360, 760, startedDocked = false))
        assertEquals(FloatingBallPosition(0, 155), FloatingBallGeometry.dragPosition(start, false, 20, 5, 48,
            0, 0, 360, 760, startedDocked = true))
    }

    @Test fun reportedVisibilityFollowsTheLiveWindowAcrossLockReviewAndRecovery() {
        fun state(ready: Boolean = true, busy: Boolean = false, review: Boolean = false,
                  ball: Boolean = false, panel: Boolean = false) =
            floatingWindowState(ready, busy, review, ball, panel)
        assertEquals(FloatingWindowState.WAITING_FOR_WINDOW, state())
        assertEquals(FloatingWindowState.BALL_VISIBLE, state(ball = true))
        assertEquals(FloatingWindowState.LOCKED, state(ready = false, ball = true))
        assertEquals(FloatingWindowState.PROCESSING, state(busy = true, ball = true))
        assertEquals(FloatingWindowState.WAITING_FOR_WINDOW, state(busy = true, review = true))
        assertEquals(FloatingWindowState.REVIEW_VISIBLE, state(busy = true, review = true, panel = true))
        assertEquals(FloatingWindowState.LOCKED, state(ready = false, busy = true, review = true, panel = true))
    }

    @Test fun bitmapAndUriReviewMappingPreservesOnlyTheRecognizedTimeComponents() {
        val base = PaymentCaptureCandidate(CaptureDisposition.REVIEW, amountMinor = 198,
            direction = Direction.EXPENSE, autoBookEligible = true)
        val day = "2026-10-25"
        for ((candidate, expected) in listOf(base to "", base.copy(localDate = day) to day,
            base.copy(localDate = day, localTime = "19:32") to "${day}T19:32",
            base.copy(localDate = day, localTime = "19:32:15") to "${day}T19:32:15")) {
            val draft = assertNotNull(CaptureRecognizer.reviewCandidate(candidate, "offline", "sample").draft)
            assertEquals(expected, draft.occurrence)
            assertEquals(expected.length == 19, draft.autoBookEligible)
            if (!draft.autoBookEligible) assertTrue(draft.warnings.isNotEmpty())
        }
    }

    @Test fun receiptNoteKeepsBothTheMerchantAndThePurchasedItem() {
        fun recognize(vararg rows: String): CaptureDraftUi {
            val result = OcrResult(rows.mapIndexed { index, text ->
                val y = 32f * index
                OcrTextBlock(text, .99f, listOf(OcrPoint(10f, y), OcrPoint(210f, y),
                    OcrPoint(210f, y + 20f), OcrPoint(10f, y + 20f)))
            }, "offline")
            val candidate = PaymentScreenshotParser.parse(result)
            return assertNotNull(CaptureRecognizer.reviewCandidate(candidate, "offline", "sample").draft)
        }
        val payment = arrayOf("支付成功", "支付金额：￥42.60")
        val draft = recognize(*payment, "商户名称：青原咖啡店", "商品说明：手冲咖啡", "支付方式")
        assertEquals("青原咖啡店 · 手冲咖啡", draft.note)
        assertEquals("青原咖啡店", draft.copy(note = "朋友聚餐").merchant)
        assertEquals("青原咖啡店",
            recognize(*payment, "商户名称：青原咖啡店", "商品说明：青原咖啡店", "支付方式").note)
        val itemOnly = recognize(*payment, "商品说明：手冲咖啡", "支付方式")
        assertNull(itemOnly.merchant)
        assertEquals("手冲咖啡", itemOnly.note)
        assertEquals("青原咖啡店", recognize(*payment, "商户全称青原咖啡店").merchant)
        assertNull(recognize(*payment, "收款方账号：尾号1234").merchant)
    }

    @Test fun aScreenshotCallbackIsConsumedOnceAndCancellationRejectsLateDelivery() {
        val gate = FloatingCaptureRequestGate()
        val first = assertNotNull(gate.begin())
        assertNull(gate.begin(), "Rapid taps must not create concurrent captures")
        assertTrue(gate.claimScreenshot(first))
        assertFalse(gate.claimScreenshot(first), "A duplicated platform callback must not run OCR twice")
        gate.cancel()
        assertFalse(gate.isCurrent(first))
        assertFalse(gate.finish(first))
        val second = assertNotNull(gate.begin())
        assertNotEquals(first, second)
        assertFalse(gate.claimScreenshot(first))
        assertTrue(gate.claimScreenshot(second))
        assertTrue(gate.finish(second))
        assertFalse(gate.finish(second))
    }

    @Test fun anExpiredRequestCannotEndItsReplacement() {
        val gate = FloatingCaptureRequestGate()
        val expired = assertNotNull(gate.begin())
        gate.cancel()
        val replacement = assertNotNull(gate.begin())
        assertFalse(gate.finish(expired))
        assertTrue(gate.isCurrent(replacement))
    }

    @Test fun floatingPositionClampsMalformedSavedCoordinatesAndResizesWithinInsets() {
        assertEquals(FloatingBallPosition(290, 330), FloatingBallGeometry.position(320, 800, 60, 20, 100, true, .5f))
        assertEquals(FloatingBallPosition(0, 20), FloatingBallGeometry.position(320, 800, 60, 20, 100, false, -4f))
        assertEquals(FloatingBallPosition(290, 740), FloatingBallGeometry.position(320, 800, 60, 20, 0, true, 7f))
        assertEquals(FloatingBallPosition(290, 380), FloatingBallGeometry.position(320, 800, 60, 20, 0, true, Float.NaN))
        assertEquals(FloatingBallPosition(0, 0), FloatingBallGeometry.position(30, 30, 60, 0, 0, true, .9f))
        assertEquals(FloatingBallPosition(289, 0), FloatingBallGeometry.position(320, 800, 61, 0, 0, true, 0f))
    }

    @Test fun dragPersistenceUsesAvailableHeightRatherThanAbsoluteScreenPixels() {
        assertEquals(.5f, FloatingBallGeometry.verticalFraction(380, 800, 60, 20, 0))
        assertEquals(0f, FloatingBallGeometry.verticalFraction(-10, 800, 60, 20, 0))
        assertEquals(1f, FloatingBallGeometry.verticalFraction(900, 800, 60, 20, 0))
        assertEquals(.5f, FloatingBallGeometry.verticalFraction(10, 30, 60, 0, 0))
    }

    @Test fun draggingADockedCircleRevealsItsHiddenHalfWithoutChangingThePointerAnchor() {
        // Content bounds exclude a 10px cutout on the left and a 20px navigation bar below.
        val left = FloatingBallPosition(10, 100)
        val right = FloatingBallPosition(300, 100)
        assertEquals(FloatingBallPosition(60, 136),
            FloatingBallGeometry.dragPosition(left, false, 80, 36, 60, 10, 20, 330, 580))
        assertEquals(FloatingBallPosition(220, 136),
            FloatingBallGeometry.dragPosition(right, true, -80, 36, 60, 10, 20, 330, 580))
        assertEquals(FloatingBallPosition(270, 520),
            FloatingBallGeometry.dragPosition(left, false, 1000, 1000, 60, 10, 20, 330, 580))
        assertEquals(FloatingBallPosition(10, 20),
            FloatingBallGeometry.dragPosition(right, true, -1000, -1000, 60, 10, 20, 330, 580))
    }

    @Test fun notificationCanOnlyConfirmTheExactBookingCurrentlyInThePanel() {
        val draft = CaptureDraftUi(amount = "1.98", direction = Direction.EXPENSE, occurrence = "2026-11-27T12:00:00", note = "茶")
        val original = FloatingCaptureReview("capture-A", draft.occurrence, "dataset-1", draft, emptyList(),
            emptyList(), "ledger-1", "category-1", contentVersion = 12, expiresAt = 120_000,
            quickConfirmAllowed = true, autoBookAllowed = false)
        assertTrue(original.copy().matchesNotification(original))
        // A notification still pins the observed version when background auto-booking is disabled.
        assertEquals(12L, original.expectedVersion(FloatingCaptureSubmission.NOTIFICATION))
        assertFailsWith<IllegalStateException> { original.expectedVersion(FloatingCaptureSubmission.AUTOMATIC) }
        assertEquals(12L, original.copy(autoBookAllowed = true).expectedVersion(FloatingCaptureSubmission.AUTOMATIC))
        assertEquals(12L, original.expectedVersion(FloatingCaptureSubmission.PANEL))
        val changed = listOf(
            original.copy(requestId = "capture-B"), original.copy(datasetId = "dataset-2"), original.copy(contentVersion = 13),
            original.copy(ledgerId = "ledger-2"), original.copy(categoryId = null),
            original.copy(draft = draft.copy(amount = "19.80")), original.copy(draft = draft.copy(direction = Direction.INCOME)),
            original.copy(draft = draft.copy(occurrence = "2026-11-27T13:00:00")), original.copy(draft = draft.copy(note = "咖啡")),
        )
        changed.forEach { assertFalse(it.matchesNotification(original)) }
    }

    @Test fun ambiguousTimeNeedsAnExplicitPanelChoiceEvenWhenATransactionTimeWasPrefilled() {
        val time = "2026-11-25T21:58:51"
        val expense = Direction.EXPENSE
        val state = LedgerState("dataset", ledgers = listOf(Ledger("l", "日常")),
            categories = listOf(Category("c", "l", expense, "其他支出")))
        val transaction = CaptureTimeCandidate("2026-11-25", "21:58:51", CaptureTimeSource.TRANSACTION)
        val gallery = CaptureTimeCandidate("2026-11-26", "09:32", CaptureTimeSource.GALLERY)
        val source = CaptureDraftUi(amount = "36.60", direction = expense, occurrence = time,
            autoBookEligible = true, timeCandidates = listOf(transaction, gallery))
        val review = state.floatingReview(source, "request", "2026-11-27T14:00:00", 120000)
        assertTrue(review.requiresTimeChoice)
        assertFalse(review.quickConfirmAllowed)
        assertFalse(review.autoBookAllowed)
        assertFalse(review.acceptsTimeChoice(FloatingCaptureSubmission.PANEL))
        val chosen = review.copy(timeConfirmed = true)
        assertTrue(chosen.acceptsTimeChoice(FloatingCaptureSubmission.PANEL))
        assertFalse(chosen.acceptsTimeChoice(FloatingCaptureSubmission.NOTIFICATION))
        assertFalse(chosen.acceptsTimeChoice(FloatingCaptureSubmission.AUTOMATIC))
        val single = state.floatingReview(source.copy(timeCandidates = listOf(transaction)), "one", time, 120000)
        assertTrue(single.quickConfirmAllowed)
        assertTrue(single.autoBookAllowed)
    }

    @Test fun reacquiringReviewKeepsThePrintedAndGeneratedPartsOfTheChosenTime() {
        val candidate = CaptureTimeCandidate(null, "08:34", CaptureTimeSource.SCREEN)
        val reference = "2026-11-27T12:45:16"
        val ledger = Ledger("l", "日常")
        val state = LedgerState("dataset", ledgers = listOf(ledger))
        val draft = CaptureDraftUi(direction = Direction.EXPENSE, occurrence = "2026-11-27T08:34:16",
            timeCandidates = listOf(candidate))
        val chosen = state.floatingReview(draft, "request", reference, 120000)
            .copy(selectedTimeCandidate = candidate, timeConfirmed = true)
        val secondReview = chosen.forRecheck(state, FloatingCaptureDuplicate.SameDayAmount("2026-11-27", 100, state.contentVersion))
        val displayed = assertNotNull(secondReview.selectedTimeCandidate?.complete(secondReview.capturedAt))
        assertEquals(draft.occurrence, displayed.occurrence)
        assertEquals(listOf(0..3, 5..6, 8..9, 17..18), displayed.generatedRangesFor(draft.occurrence))
    }

    @Test fun refundOpensForManualChoiceAndRechecksTheChosenExpenseBeforeWriting() {
        val time = "2026-12-07T09:00:00"
        val state = LedgerState("dataset", ledgers = listOf(Ledger("l", "日常")),
            categories = listOf(Category("food", "l", Direction.EXPENSE, "餐饮"), Category("in", "l", Direction.INCOME, "其他收入")),
            entries = listOf(Entry("payment", "l", EntryKind.EXPENSE, 10, "food", time, note = "早餐",
                createdAt = time, updatedAt = time, creationOperationId = "paid")))
        val draft = CaptureDraftUi(direction = Direction.INCOME, isRefund = true, amount = "0.10", occurrence = time,
            autoBookEligible = true)
        val review = state.floatingReview(draft, "request", time, 120000)
        assertNull(review.refundParentId)
        assertFalse(review.quickConfirmAllowed)
        assertFalse(review.autoBookAllowed)
        assertEquals("payment", review.refundExpenses.single().expense.id)
        assertEquals("payment", review.duplicateExpenseId)
        assertIs<FloatingCaptureDuplicate.SameDayAmount>(review.duplicate)
        assertNull(state.floatingDuplicate(null, 10, time, excludingExpenseId = "payment"))
        val linked = review.copy(refundParentId = "payment")
        assertTrue(linked.hasCurrentFiling(state))
        assertFalse(linked.matchesNotification(review))
        val changed = state.copy(contentVersion = 2, entries = emptyList())
        assertFalse(linked.hasCurrentFiling(changed))
        val retry = linked.forRecheck(changed, null)
        assertEquals("payment", retry.refundParentId)
        assertTrue(retry.refundExpenses.isEmpty())
        assertFalse(retry.hasCurrentFiling(changed))
        assertTrue(retry.copy(refundParentId = null).hasCurrentFiling(changed))
    }

    @Test fun receiptCategoryReachesTheSelectedLedgerAndQuickActionWithoutWideningAutomaticBooking() {
        val dir = Direction.EXPENSE
        val state = LedgerState("dataset", ledgers = listOf(Ledger("work", "工作"), Ledger("home", "日常")),
            categories = listOf(Category("other", "home", dir, "其他支出"), Category("food", "home", dir, "餐饮"),
                Category("cafeteria", "work", dir, "餐饮")), preferences = listOf(com.dawnyew.core.UserPreference("lastLedgerId", "home")))
        val occurrence = "2026-11-25T21:58:51"
        val draft = CaptureDraftUi(direction = dir, amount = "36.60", occurrence = occurrence,
            categoryHint = CaptureCategoryHint.DINING, autoBookEligible = true)
        val review = state.floatingReview(draft, "request", occurrence, 120000)
        assertEquals("home", review.ledgerId)
        assertEquals("food", review.categoryId)
        assertTrue(review.quickConfirmAllowed)
        assertFalse(review.autoBookAllowed)
        val edited = review.copy(categoryId = "other")
        assertTrue(edited.hasCurrentFiling(state))
        assertFalse(edited.matchesNotification(review))
    }

    @Test fun unavailableLedgerAndCategoryProduceTheSameFallbackLabelAsTheWrite() {
        val dir = Direction.EXPENSE
        val active = Ledger("l", "日常")
        val disabled = Category("hidden", "l", dir, "截图记账", enabled = false)
        val state = LedgerState("dataset", ledgers = listOf(Ledger("old", "旧", archived = true), active),
            categories = listOf(disabled))
        val draft = CaptureDraftUi(direction = dir, amount = "9.99", occurrence = "2026-11-24T01:15:12")
        val original = state.floatingReview(draft, "request", draft.occurrence, 120000)
        assertEquals("l", original.ledgerId)
        assertNull(original.categoryId)
        assertEquals("截图记账2", original.fallbackCategoryName("l", dir))
        assertFalse(original.quickConfirmAllowed)
        val enabled = Category("food", "l", dir, "餐饮")
        val latest = state.copy(contentVersion = state.contentVersion + 1, categories = state.categories + enabled)
        assertFalse(original.hasCurrentFiling(latest))
        val refreshed = original.forRecheck(latest, null)
        assertEquals("food", refreshed.categoryId)
        assertTrue(refreshed.hasCurrentFiling(latest))
    }

    @Test fun duplicateAcknowledgementBindsTheFinalAmountDateAndVersionToThePanel() {
        val day = "2026-11-26"
        val time = "${day}T10:00:00"
        val entry = Entry("entry", "ledger", EntryKind.INCOME, 1234, "category", time, createdAt = time,
            updatedAt = time, creationOperationId = "old", captureFingerprint = "first-image", deletionGroupId = "trash")
        val state = LedgerState("dataset", contentVersion = 10, entries = listOf(entry))
        val draft = CaptureDraftUi(amount = "12.34", occurrence = time, note = "手动修改的备注", direction = Direction.INCOME)
        val review = FloatingCaptureReview("new", time, state.datasetId, draft, emptyList(), emptyList(),
            "ledger", "category", state.contentVersion, 5000, quickConfirmAllowed = true, autoBookAllowed = true)
        assertEquals(FloatingCaptureDuplicate.ExactImage, state.floatingDuplicate("first-image", 9999, "2026-11-27T00:00:00"))
        assertNull(state.floatingDuplicate("second-image", 1235, time))
        assertNull(state.floatingDuplicate("second-image", 1234, "2026-11-27T00:00:00"))
        val match = assertIs<FloatingCaptureDuplicate.SameDayAmount>(state.floatingDuplicate("second-image", 1234, time))
        val recheck = review.forRecheck(state, match)
        assertEquals(review.draft.amount, recheck.draft.amount)
        assertEquals(review.draft.occurrence, recheck.draft.occurrence)
        assertEquals(review.draft.note, recheck.draft.note)
        assertFalse(recheck.quickConfirmAllowed)
        assertFalse(recheck.autoBookAllowed)
        assertFalse(recheck.permitsDuplicate(FloatingCaptureSubmission.PANEL, match))
        val checked = recheck.copy(acknowledgedDuplicate = match)
        assertTrue(checked.permitsDuplicate(FloatingCaptureSubmission.PANEL, match))
        assertFalse(checked.permitsDuplicate(FloatingCaptureSubmission.NOTIFICATION, match))
        assertFalse(checked.permitsDuplicate(FloatingCaptureSubmission.AUTOMATIC, match))
        for (changed in listOf(match.copy(day = "2026-11-27"), match.copy(amountMinor = 1000), match.copy(contentVersion = 11))) {
            assertFalse(checked.permitsDuplicate(FloatingCaptureSubmission.PANEL, changed))
        }
        assertEquals(11L, checked.expectedVersion(FloatingCaptureSubmission.PANEL, checkedVersion = 11))
        assertEquals(10L, checked.expectedVersion(FloatingCaptureSubmission.NOTIFICATION, checkedVersion = 11))
    }
}
