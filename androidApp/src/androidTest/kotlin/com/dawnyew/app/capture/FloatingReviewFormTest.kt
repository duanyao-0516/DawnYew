package com.dawnyew.app.capture

import android.content.res.Configuration
import android.accessibilityservice.AccessibilityServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.os.SystemClock
import android.util.TypedValue
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dawnyew.app.MainActivity
import com.dawnyew.core.*
import com.dawnyew.presentation.CaptureDraftUi
import java.io.File
import kotlin.test.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.ceil
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

private fun saveSyntheticForm(form: FloatingReviewForm, path: File) {
    val bitmap = Bitmap.createBitmap(form.width, form.height, Bitmap.Config.ARGB_8888)
    try {
        form.draw(Canvas(bitmap))
        path.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    } finally { bitmap.recycle() }
}

private fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup)
    (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

private fun FloatingReviewForm.layoutDp(width: Int, height: Int, wrapHeight: Boolean = false) {
    val density = resources.displayMetrics.density
    val w = (width * density).toInt()
    val h = (height * density).toInt()
    val mode = if (wrapHeight) View.MeasureSpec.AT_MOST else View.MeasureSpec.EXACTLY
    measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, mode))
    layout(0, 0, measuredWidth, measuredHeight)
}

/** Sample actual native drawables including transparent row backgrounds and their containing surface. */
private fun backgroundStrip(view: View, includeParents: Boolean, x: Int = view.width / 2): List<Int> {
    val bitmap = Bitmap.createBitmap(1, view.height, Bitmap.Config.ARGB_8888)
    try {
        val canvas = Canvas(bitmap)
        val chain = if (includeParents) generateSequence(view) { it.parent as? View }.toList().asReversed() else listOf(view)
        for (layer in chain) {
            // A density-aware ConstantState clone rescales programmatic InsetDrawable pixel insets.
            // Paint the bound instance used by this view and restore its original bounds.
            val drawable = layer.background ?: continue
            val previous = drawable.copyBounds()
            canvas.save()
            try {
                canvas.translate(-((layer.width - view.width) / 2f + x), -(layer.height - view.height) / 2f)
                drawable.setBounds(0, 0, layer.width, layer.height)
                drawable.draw(canvas)
            } finally {
                drawable.bounds = previous
                canvas.restore()
            }
        }
        return List(view.height) { bitmap.getPixel(0, it) }
    } finally { bitmap.recycle() }
}

private fun contrast(foreground: Int, background: Int): Double {
    val a = Color.luminance(foreground).toDouble()
    val b = Color.luminance(background).toDouble()
    return (max(a, b) + .05) / (min(a, b) + .05)
}

private fun assertContentSizedChip(chip: RadioButton) {
    val density = chip.resources.displayMetrics.density
    val name = chip.text.toString()
    assertTrue(chip.compoundDrawablesRelative.all { it == null } && chip.buttonDrawable == null, "$name needs no icon")
    val scaledText = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 13f, chip.resources.displayMetrics)
    assertTrue(abs(chip.textSize - scaledText) <= 1, "$name should use the configured 13sp text size")
    val painted = backgroundStrip(chip, false).count { Color.alpha(it) >= 128 }
    val contentWidth = chip.paint.measureText(name)
    val renderedLine = chip.layout.getLineBottom(0) - chip.layout.getLineTop(0)
    Log.i("DawnYewReviewTest", "$name fontScale=${chip.resources.configuration.fontScale} nominal=${chip.lineHeight / density} rendered=${renderedLine / density} fill=${painted / density} target=${chip.height / density} width=${chip.width / density}dp")
    assertTrue(abs(chip.width - contentWidth - 18 * density) <= 2 * density,
        "$name occupied ${chip.width / density}dp for ${contentWidth / density}dp of text")
    assertTrue(abs(chip.height - renderedLine - 8 * density) <= 1,
        "$name touch height ${chip.height / density}dp for ${renderedLine / density}dp of rendered Chinese text")
    assertTrue(abs(painted - renderedLine - 4 * density) <= 2,
        "$name painted ${painted / density}dp for ${renderedLine / density}dp of rendered Chinese text")
    val edge = backgroundStrip(chip, false, 1).count { Color.alpha(it) >= 128 }
    assertTrue(edge < painted / 2, "$name must have semicircular ends")
}

@RunWith(AndroidJUnit4::class)
class FloatingReviewFormTest {
    @Test fun trustedTimeAndOptionalCurrentClockWorkInTheSameFloatingReview() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val context = ContextThemeWrapper(instrumentation.targetContext, android.R.style.Theme_Material_Light_NoActionBar)
            val opening = "2025-06-14T12:01:02"
            val tap = "2025-06-14T12:01:17"
            val printed = CaptureTimeCandidate("2025-06-11", "16:27", CaptureTimeSource.ORDER)
            val draft = CaptureDraftUi("47.60", "2025-06-11T16:27:00", direction = Direction.EXPENSE,
                timeCandidates = listOf(printed), preferredTime = printed)
            val review = FloatingCaptureReview("time-fixture", opening, "dataset", draft,
                listOf(Ledger("l", "日常")), listOf(Category("c", "l", Direction.EXPENSE, "购物")),
                "l", "c", 1L, 1000L, false, false, selectedTimeCandidate = printed)
            val controls = FloatingReviewForm.Controls(context)
            val form = FloatingReviewForm(context, review, false, { tap }, {}, controls) { _, _ -> }
            assertTrue(controls.confirm.isEnabled)
            assertEquals("2025-06-11 16:27:00", controls.occurrence.text.toString())
            assertTrue(descendants(form).filterIsInstance<Button>().single { it.text.startsWith("下单时间") }.isSelected)
            descendants(form).filterIsInstance<Button>().single { it.text.toString() == "使用当前时间" }.performClick()
            assertTrue(controls.confirm.isEnabled)
            assertEquals(tap, form.snapshot().draft.occurrence)
            assertEquals(CaptureTimeSource.CURRENT, form.snapshot().selectedTimeCandidate?.source)
            val empty = review.copy(draft = draft.copy(timeCandidates = emptyList(), preferredTime = null, occurrence = ""), selectedTimeCandidate = null)
            val blank = FloatingReviewForm.Controls(context)
            val other = FloatingReviewForm(context, empty, false, { tap }, {}, blank) { _, _ -> }
            assertFalse(blank.confirm.isEnabled)
            descendants(other).filterIsInstance<Button>().single { it.text.toString() == "使用当前时间" }.performClick()
            assertEquals(tap, other.snapshot().draft.occurrence)
            assertTrue(blank.confirm.isEnabled)
        }
    }

    @Test fun chipSelectionAndTimeConfirmationSurviveSmallScreensAndLargeText() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val base = instrumentation.targetContext
            val configuration = Configuration(base.resources.configuration).apply { fontScale = 1.55f }
            val context = ContextThemeWrapper(base.createConfigurationContext(configuration), android.R.style.Theme_Material_Light_NoActionBar)
            val now = "2026-11-27T20:33:42"
            val review = FloatingCaptureReview(
                "fixture", now, "fixture-dataset", CaptureDraftUi(amount = "7.20", direction = Direction.EXPENSE,
                    occurrence = "2026-11-26T09:08:07", timeCandidates = listOf(
                        CaptureTimeCandidate("2026-11-26", "09:08:07", CaptureTimeSource.TRANSACTION),
                        CaptureTimeCandidate(null, "10:11", CaptureTimeSource.SCREEN))),
                listOf(Ledger("l1", "生活"), Ledger("l2", "长名称的旅行账本"), Ledger("l3", "职业发展学习专项账本")), listOf(
                    Category("c1", "l1", Direction.EXPENSE, "餐饮"), Category("c2", "l2", Direction.EXPENSE, "交通")),
                "l1", "c1", 1L, 2000L, false, false,
            )
            var saved: FloatingCaptureReview? = null
            val prepared = FloatingReviewForm.Controls(context)
            assertTrue(listOf(prepared.amount, prepared.occurrence, prepared.note).all { it.parent == null && it.text.isEmpty() })
            val form = FloatingReviewForm(context, review, false, { now }, {}, prepared) { edited, _ -> saved = edited }
            assertTrue(descendants(form).containsAll(listOf(prepared.amount, prepared.occurrence, prepared.note, prepared.confirm)))
            assertEquals("7.20", prepared.amount.text.toString())
            fun text(s: String) = descendants(form).filterIsInstance<TextView>().single { it.text.toString() == s }
            fun layout() {
                val d = context.resources.displayMetrics.density
                val w = (300 * d).toInt()
                val h = (520 * d).toInt()
                form.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
                form.layout(0, 0, w, h)
            }
            layout()
            val confirm = text("确认记账") as Button
            assertFalse(confirm.isEnabled, "Multiple time candidates require an explicit choice")
            val initialTime = descendants(form).filterIsInstance<EditText>().single { it.text.contains("09:08") }
            initialTime.append(" ")
            assertFalse(confirm.isEnabled, "Changing only whitespace cannot resolve conflicting timestamps")
            initialTime.setText(initialTime.text.toString().trim())
            val unresolved = text("待核对  交易时间").text as Spanned
            assertTrue(unresolved.getSpans(0, unresolved.length, ForegroundColorSpan::class.java).isNotEmpty())
            assertTrue((text("生活") as RadioButton).isChecked)
            assertContentSizedChip(text("生活") as RadioButton)
            assertTrue(text("职业发展学习专项账本").top > text("生活").top, "Choices must wrap in the small window")
            text("长名称的旅行账本").performClick()
            assertTrue((text("交通") as RadioButton).isChecked)
            val partial = descendants(form).filterIsInstance<Button>().single { it.text.startsWith("画面其他时间") }
            assertTrue(partial.text is Spanned && (partial.text as Spanned).getSpans(0, partial.length(), ForegroundColorSpan::class.java).isNotEmpty())
            partial.performClick()
            val occurrence = descendants(form).filterIsInstance<EditText>().single { it.text.contains("10:11") }
            assertTrue(isValidOccurrence(occurrence.text.toString().replace(' ', 'T')))
            assertTrue(confirm.isEnabled)
            assertEquals(View.VISIBLE, text("交易时间 已核对").visibility)
            layout()
            fun snapshot(name: String) = saveSyntheticForm(form, File(base.getExternalFilesDir(null), name))
            snapshot("synthetic-review-form.png")
            val scroll = descendants(form).filterIsInstance<ScrollView>().single()
            val rect = Rect(0, 0, occurrence.width, occurrence.height)
            scroll.offsetDescendantRectToMyCoords(occurrence, rect)
            scroll.scrollTo(0, rect.top)
            snapshot("synthetic-review-time.png")
            confirm.performClick()
            assertEquals("l2", saved?.ledgerId)
            assertEquals("c2", saved?.categoryId)
            assertTrue(saved?.timeConfirmed == true)
            assertEquals(occurrence.text.toString().replace(' ', 'T'), saved?.draft?.occurrence)

            val submitted = assertNotNull(saved)
            val reopened = FloatingReviewForm(context, submitted, false, { now }, {}) { _, _ -> }
            val reopenedTime = descendants(reopened).filterIsInstance<EditText>().single { it.text.contains("10:11") }
            assertEquals(occurrence.text.toString(), reopenedTime.text.toString())
            assertTrue(reopenedTime.text.getSpans(0, reopenedTime.length(), ForegroundColorSpan::class.java).isNotEmpty(),
                "Reopening after a duplicate or filing change retains the generated date and seconds")
            assertTrue(descendants(reopened).filterIsInstance<TextView>().any { it.text.contains("秒由本机时间补全") })

            val normal = Configuration(base.resources.configuration).apply { fontScale = 1f; screenWidthDp = 390 }
            val regular = ContextThemeWrapper(base.createConfigurationContext(normal), android.R.style.Theme_Material_Light_NoActionBar)
            val data = review.copy(ledgers = listOf(Ledger("l1", "日常"), Ledger("l2", "旅行")),
                categories = listOf("餐饮", "交通", "购物", "其他支出").mapIndexed { i, label ->
                    Category("c${i + 1}", "l1", Direction.EXPENSE, label)
                })
            val regularForm = FloatingReviewForm(regular, data, false, { now }, {}) { _, _ -> }
            regularForm.layoutDp(390, 640, wrapHeight = true)
            saveSyntheticForm(regularForm, File(base.getExternalFilesDir(null), "synthetic-review-390.png"))
        }
    }

    @Test fun compactChoicesAndContinuousTimeRowsShowTheSelectedReadingInBothThemes() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        ActivityScenario.launch(MainActivity::class.java).use { scenario -> scenario.onActivity { activity ->
            val base = instrumentation.targetContext
            val stage = FrameLayout(activity)
            activity.setContentView(stage)
            val now = "2026-11-27T20:33:42"
            val transaction = CaptureTimeCandidate("2026-11-26", "09:08:07", CaptureTimeSource.TRANSACTION)
            val screen = CaptureTimeCandidate(null, "10:11", CaptureTimeSource.SCREEN)
            val proposal = assertNotNull(screen.complete(now))
            val sample = FloatingCaptureReview("test", now, "dataset",
                CaptureDraftUi(amount = "7.20", occurrence = transaction.value, direction = Direction.EXPENSE,
                    timeCandidates = listOf(transaction, screen)), listOf(Ledger("book", "日常"), Ledger("other", "旅行")),
                listOf("餐饮", "交通", "购物", "其他支出").mapIndexed { i, name -> Category("c$i", "book", Direction.EXPENSE, name) },
                "book", "c0", 1, 2000, false, false)
            for (dark in listOf(false, true)) {
                val config = Configuration(base.resources.configuration).apply {
                    fontScale = 1f
                    screenWidthDp = 390
                    uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                        if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
                }
                val theme = if (dark) android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar
                val context = ContextThemeWrapper(base.createConfigurationContext(config), theme)
                val density = context.resources.displayMetrics.density
                val form = FloatingReviewForm(context, sample, dark, { now }, {}) { _, _ -> }
                stage.removeAllViews()
                stage.addView(form)
                form.layoutDp(390, 640, wrapHeight = true)
                val views = descendants(form)
                val phoneTheme = if (dark) "dark" else "light"
                fun backdrop(view: View) = backgroundStrip(view, true)[view.height / 2]
                for (name in listOf("支出", "日常", "餐饮")) {
                    val chip = views.filterIsInstance<RadioButton>().single { it.text.toString() == name }
                    assertTrue(chip.isChecked)
                    assertContentSizedChip(chip)
                    assertTrue(contrast(chip.currentTextColor, backdrop(chip)) >= 4.5)
                }
                val chips = views.filterIsInstance<RadioButton>().associateBy { it.text.toString() }
                for ((first, second) in listOf("支出" to "收入", "日常" to "旅行", "餐饮" to "交通")) {
                    val left = chips.getValue(first)
                    val right = chips.getValue(second)
                    assertEquals(left.top, right.top)
                    assertTrue(abs(right.left - left.right - 6 * density) <= 1,
                        "Adjacent $first and $second capsules should share the requested 6dp spacing")
                }
                val rows = views.filterIsInstance<Button>()
                val printed = rows.single { it.text.startsWith(transaction.source.label) }
                val partial = rows.single { it.text.startsWith(screen.source.label) }
                val container = printed.parent as ViewGroup
                assertSame(container, partial.parent)
                assertTrue(container.clipToOutline, "Only the outside of the time group is rounded")
                assertTrue(partial.top - printed.bottom in 0..ceil(density).toInt(), "Rows only share a divider")
                assertFalse(printed.isSelected || partial.isSelected)
                assertFalse(partial.text.contains("本机"), "Per-row guidance stays out of the compact visual label")
                assertTrue(partial.contentDescription.contains("本机"))
                val plain = backdrop(printed)
                assertEquals(plain, backdrop(partial), "Missing seconds must not tint the whole row")
                assertTrue(Color.red(plain) - Color.blue(plain) < 20, "The group surface must not be yellow")
                val confirm = rows.single { it.text.toString() == "确认记账" }
                fun generatedInk(): Int {
                    val label = partial.text as Spanned
                    val offset = label.toString().indexOf(proposal.occurrence.replace('T', ' '))
                    assertTrue(offset >= 0)
                    val spans = label.getSpans(0, label.length, ForegroundColorSpan::class.java)
                    assertEquals(proposal.generatedRanges, spans.filter { label.getSpanStart(it) >= offset }
                        .map { (label.getSpanStart(it) - offset) until (label.getSpanEnd(it) - offset) }.sortedBy { it.first })
                    return spans.first { label.getSpanStart(it) >= offset }.foregroundColor
                }
                assertTrue(contrast(generatedInk(), plain) >= 4.5, "Unselected generated digits must remain legible in $phoneTheme")
                assertFalse(confirm.isEnabled)
                printed.performClick()
                assertTrue(printed.isSelected && !partial.isSelected && confirm.isEnabled)
                partial.performClick()
                assertTrue(!printed.isSelected && partial.isSelected && confirm.isEnabled)
                assertTrue(partial.isAttachedToWindow)
                assertTrue(partial.createAccessibilityNodeInfo().isSelected)
                val chosen = backdrop(partial)
                assertNotEquals(plain, chosen)
                assertTrue(Color.luminance(chosen) < .18f, "Selection should have a dark ink surface")
                assertEquals(chosen, backgroundStrip(partial, false, x = 1)[1],
                    "The selected row meets the divider with square edges; only the enclosing list is clipped")
                assertEquals(plain, backdrop(printed))
                assertTrue(contrast(partial.currentTextColor, chosen) >= 4.5)
                assertTrue(contrast(generatedInk(), chosen) >= 4.5, "Selected generated digits must remain legible in $phoneTheme")
                form.layoutDp(390, 640, wrapHeight = true)
                val footer = Rect(0, 0, confirm.width, confirm.height)
                form.offsetDescendantRectToMyCoords(confirm, footer)
                assertTrue(form.height < 640 * density && footer.height() > 0 && footer.bottom <= form.height - form.paddingBottom,
                    "$phoneTheme short review must wrap its content and show the whole confirmation button")
                Log.i("DawnYewReviewTest", "$phoneTheme wrapHeight=${form.height / density} confirmBottom=${footer.bottom / density}dp generatedContrast=${contrast(generatedInk(), chosen)} textContrast=${contrast(partial.currentTextColor, chosen)}")
                saveSyntheticForm(form, File(base.getExternalFilesDir(null), "synthetic-review-390-$phoneTheme.png"))
                val input = views.filterIsInstance<EditText>().single { it.text.contains("10:11") }
                input.setText("2026-11-27 10:11:08")
                assertFalse(printed.isSelected || partial.isSelected, "A changed value is the user's own time")
                assertTrue(confirm.isEnabled)
                assertEquals("2026-11-27T10:11:08", form.snapshot().draft.occurrence)
            }
        } }
    }

    @Test fun enablingSystemTouchExplorationKeepsAnAccessibleTarget() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val manager = context.getSystemService(AccessibilityManager::class.java)
        val automation = instrumentation.uiAutomation
        val oldFlags = automation.serviceInfo.flags
        val initial = manager.isTouchExplorationEnabled
        fun awaitState(expected: Boolean) {
            val until = SystemClock.elapsedRealtime() + 5_000
            while (manager.isTouchExplorationEnabled != expected && SystemClock.elapsedRealtime() < until) SystemClock.sleep(50)
            assertEquals(expected, manager.isTouchExplorationEnabled, "System touch exploration state")
        }
        try {
            automation.serviceInfo = automation.serviceInfo.apply { flags = oldFlags or AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE }
            awaitState(true)
            instrumentation.runOnMainSync {
                val now = "2026-11-27T20:33:42"
                val review = FloatingCaptureReview("test", now, "dataset",
                    CaptureDraftUi(amount = "1.00", direction = Direction.EXPENSE), listOf(Ledger("id", "日常")),
                    emptyList(), "id", null, 1, 2000, false, false)
                val form = FloatingReviewForm(context, review, false, { now }, {}) { _, _ -> }
                form.layoutDp(390, 640)
                val chip = descendants(form).filterIsInstance<RadioButton>().single { it.text.toString() == "日常" }
                assertTrue(chip.height >= (48 * context.resources.displayMetrics.density).toInt(), "Touch exploration target is at least 48dp")
            }
        } finally {
            automation.serviceInfo = automation.serviceInfo.apply { flags = oldFlags }
            awaitState(initial)
        }
    }
}
