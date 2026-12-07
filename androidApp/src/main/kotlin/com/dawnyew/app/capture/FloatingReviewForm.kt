package com.dawnyew.app.capture

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.text.InputFilter
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.accessibility.AccessibilityManager
import android.view.inputmethod.EditorInfo
import android.widget.*
import androidx.core.widget.doAfterTextChanged
import com.dawnyew.core.*
import kotlin.math.roundToInt

internal class FloatingReviewForm(
    context: Context,
    private val original: FloatingCaptureReview,
    dark: Boolean,
    private val now: () -> String,
    private val cancel: () -> Unit,
    private val controls: Controls = Controls(context),
    private val save: (FloatingCaptureReview, FloatingCaptureSubmission) -> Unit,
) : LinearLayout(context) {
    /** Unattached and empty until consumed by the actual review, including the first system widget inflation. */
    internal class Controls(val context: Context) {
        private fun editor(type: Int) = EditText(context).apply {
            inputType = type
            setSingleLine(true)
            textSize = 15f
            includeFontPadding = false
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
        }
        val amount = editor(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        val occurrence = editor(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        val note = editor(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)
        val duplicate = CheckBox(context)
        val confirm = Button(context)
        val cancel = Button(context)
        val expense = RadioButton(context)
        val income = RadioButton(context)
    }
    private val ink = if (dark) 0xFFEDF3F4.toInt() else 0xFF162C30.toInt()
    private val secondary = if (dark) 0xFFB6C3C6.toInt() else 0xFF506168.toInt()
    private val touchExploration = context.getSystemService(AccessibilityManager::class.java).isTouchExplorationEnabled
    private val roomyTargets = resources.configuration.fontScale >= 1.30f || touchExploration
    private val surface = if (dark) 0xFF19252A.toInt() else Color.WHITE
    private val field = if (dark) 0xFF243338.toInt() else 0xFFF3F6F5.toInt()
    private val outline = if (dark) 0xFF405158.toInt() else 0xFFD8E2E0.toInt()
    private val selected = if (dark) 0xFF214A47.toInt() else 0xFF204642.toInt()
    private val accent = if (dark) 0xFF77DACA.toInt() else 0xFF00695F.toInt()
    private val onAccent = if (dark) 0xFF003A32.toInt() else Color.WHITE
    private val red = if (dark) 0xFFFFAAA9.toInt() else 0xFFAC343B.toInt()
    private val amber = if (dark) 0xFFFFCE68.toInt() else 0xFF805200.toInt()
    private val chosenTimeFill = if (dark) 0xFF101D20.toInt() else 0xFF204642.toInt()
    private val chosenTimeAmber = 0xFFFFD278.toInt()
    private val heading = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        val cat = FloatingCatView(context).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        addView(cat, LayoutParams(dp(23), dp(23)).apply { marginEnd = dp(6) })
        addView(text(if (original.draft.isRefund) "确认这笔退款" else "确认这笔记账", 18f, ink).apply { typeface = Typeface.DEFAULT_BOLD })
    }
    private val fields = LinearLayout(context).apply { orientation = VERTICAL }
    private val actions = LinearLayout(context)
    private val ledgers = original.ledgers.filterNot { it.archived }
    private var ledgerId = ledgers.find { it.id == original.ledgerId }?.id ?: ledgers.firstOrNull()?.id
    private var direction = if (original.draft.isRefund) Direction.INCOME else original.draft.direction
    private var categoryId = original.categoryId
    private var timeConfirmed = original.timeConfirmed
    private var amountEdited = false
    private var submitted = false
    private var writingCandidate = false
    private var selectedCandidate = original.selectedTimeCandidate
    private var selectedTime = selectedCandidate?.complete(original.capturedAt)
    private val timeOptions = mutableListOf<TimeOption>()
    private val amount = input(controls.amount, original.draft.amount)
    private val occurrence = input(controls.occurrence, original.draft.occurrence.replace('T', ' '))
    private val note = input(controls.note, original.draft.note)
    private val directions = ReviewChipFlow(context)
    private val books = ReviewChipFlow(context)
    private val categories = ReviewChipFlow(context)
    private val refundOptions = if (original.draft.isRefund) FloatingRefundOptions(context, original, ink, ::refresh) else null
    private val timeHint = text("", 12f, amber)
    private val checks = text("", 13f, secondary)
    private val status = text("", 12f, secondary)
    private var cramped = false
    private val duplicate = original.duplicate as? FloatingCaptureDuplicate.SameDayAmount
    private val duplicateChoice = controls.duplicate.apply {
        text = "已核对，这是另一笔交易"; textSize = 14f; setTextColor(ink)
        minHeight = dp(48); isChecked = duplicate != null && original.acknowledgedDuplicate == duplicate
    }
    private val error = text("", 13f, red)
    private val confirm: Button = button(controls.confirm, "确认记账", true) { submit(null) }

    init {
        orientation = VERTICAL
        isFocusableInTouchMode = true
        background = shape(surface, 14, outline)
        addView(heading)
        addView(ScrollView(context).apply { addView(fields) }, LayoutParams(-1, 0, 1f))
        amount.textSize = 20f
        amount.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        amount.filters = arrayOf(InputFilter.LengthFilter(12))
        val money = group("金额（元）", amount)
        val type = group("收支方向", directions)
        val firstRow = LinearLayout(context)
        val sideBySide = resources.configuration.screenWidthDp >= 335 && resources.configuration.fontScale <= 1.35f
        if (refundOptions != null) {
            firstRow.addView(money, LayoutParams(-1, -2))
        } else if (sideBySide) {
            firstRow.addView(money, LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
            firstRow.addView(type, LayoutParams(0, -2, 1f))
        } else {
            firstRow.orientation = VERTICAL
            firstRow.addView(money); firstRow.addView(type)
        }
        fields.addView(checks)
        fields.addView(firstRow)
        refundOptions?.let { fields.addView(group("关联原支出", it)) }
        fields.addView(books)
        fields.addView(categories)
        fields.addView(inlineInput("交易时间", occurrence))
        occurrence.hint = "YYYY-MM-DD HH:mm:ss"
        fields.addView(timeHint)
        val timeChoices = original.draft.timeCandidates.withCurrentTimeChoice(original.capturedAt)
        if (timeChoices.isNotEmpty()) {
            val list = LinearLayout(context).apply {
                orientation = VERTICAL
                background = shape(field, 8, outline)
                clipToOutline = true
                setPadding(dp(1), dp(1), dp(1), dp(1))
                dividerDrawable = GradientDrawable().apply { setColor(outline); setSize(1, dp(1)) }
                showDividers = SHOW_DIVIDER_MIDDLE
            }
            timeChoices.forEach { candidate ->
                val row = TimeOption(candidate, candidate.complete(original.capturedAt))
                timeOptions.add(row)
                list.addView(row, LayoutParams(-1, -2))
            }
            val hasGenerated = timeOptions.any { it.completion?.generatedRanges?.isNotEmpty() == true }
            fields.addView(caption(when {
                hasGenerated -> "候选时间 · 琥珀色数字为补全值"
                timeChoices.any { it.source == CaptureTimeSource.CURRENT } -> "时间选择"
                else -> "识别到的时间"
            }))
            fields.addView(list)
        }
        note.filters = arrayOf(InputFilter.LengthFilter(500))
        fields.addView(inlineInput("备注", note))
        fields.addView(duplicateChoice)
        fields.addView(error)
        error.visibility = GONE
        addView(status)
        actions.addView(button(controls.cancel, "取消", false, cancel), LayoutParams(0, -2, .8f).apply { marginEnd = dp(8) })
        actions.addView(confirm, LayoutParams(0, -2, 1.2f))
        addView(actions)
        renderDirections()
        renderBooks()
        renderCategories()
        amount.doAfterTextChanged { amountEdited = true; refresh() }
        var previousOccurrence = enteredTime()
        occurrence.doAfterTextChanged {
            val value = enteredTime()
            if (!writingCandidate && value != previousOccurrence) {
                timeConfirmed = isValidOccurrence(value)
                refresh()
            }
            previousOccurrence = value
        }
        duplicateChoice.setOnCheckedChangeListener { _, _ -> refresh() }
        fit(false)
        refresh()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
    private fun shape(color: Int, radius: Int, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radius).toFloat(); if (stroke != null) setStroke(dp(1), stroke)
    }
    private fun ripple(drawable: GradientDrawable) = RippleDrawable(ColorStateList.valueOf(0x26888888), drawable, null)
    private fun text(value: CharSequence, size: Float, color: Int) = TextView(context).apply {
        text = value; textSize = size; setTextColor(color); includeFontPadding = false
    }
    private fun caption(value: String) = text(value, 12f, secondary).apply {
        setPadding(0, dp(3), 0, dp(1)); typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private fun group(title: String, view: View) = LinearLayout(context).apply {
        orientation = VERTICAL
        view.id = View.generateViewId()
        addView(caption(title).apply { labelFor = view.id })
        addView(view, LayoutParams(-1, -2))
    }
    private fun inlineInput(title: String, view: EditText): LinearLayout {
        if (resources.configuration.screenWidthDp < 335 || resources.configuration.fontScale > 1.35f) return group(title, view)
        return LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            view.id = View.generateViewId()
            addView(caption(title).apply { labelFor = view.id; setPadding(0, 0, 0, 0) },
                LayoutParams(dp(55), -2))
            addView(view, LayoutParams(0, -2, 1f))
            setPadding(0, dp(1), 0, dp(1))
        }
    }
    private fun inputRule(color: Int, thickness: Int) = LayerDrawable(arrayOf(shape(color, 0))).apply {
        setLayerHeight(0, dp(thickness))
        setLayerGravity(0, Gravity.BOTTOM or Gravity.FILL_HORIZONTAL)
    }
    private fun input(view: EditText, value: String) = view.apply {
        setText(value)
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), inputRule(accent, 2))
            addState(intArrayOf(), inputRule(outline, 1))
        }
        setTextColor(ink); setHintTextColor(secondary); setPadding(dp(4), dp(2), dp(4), dp(3))
        minHeight = dp(if (roomyTargets) 48 else 36)
        setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_DONE) { finishEditing(); true } else false
        }
    }
    private fun button(view: Button, title: CharSequence, primary: Boolean, onClick: () -> Unit) = view.apply {
        text = title; textSize = 15f; isAllCaps = false; minHeight = dp(48); minimumHeight = dp(48)
        setPadding(dp(8), dp(3), dp(8), dp(3)); setTextColor(if (primary) onAccent else ink)
        background = ripple(shape(if (primary) accent else field, 8)); stateListAnimator = null
        setOnClickListener { onClick() }
    }
    private fun chip(group: ReviewChipFlow, value: String, chosen: Boolean, view: RadioButton = RadioButton(context), choose: () -> Unit) {
        group.addView(view.apply {
            text = value; textSize = 13f; buttonDrawable = null; isChecked = chosen
            includeFontPadding = false
            gravity = Gravity.CENTER
            minWidth = if (touchExploration) dp(48) else 0
            minHeight = if (touchExploration) dp(48) else 0
            minimumWidth = minWidth; minimumHeight = minHeight
            stateListAnimator = null
            fun appearance(checked: Boolean) {
                setTextColor(if (checked) Color.WHITE else ink)
                val pill = shape(if (checked) selected else field, 100)
                val textInset = dp(2)
                val hitInset = if (touchExploration) maxOf(dp(2), (dp(48) - lineHeight) / 2 - textInset) else dp(2)
                background = InsetDrawable(ripple(pill), 0, hitInset, 0, hitInset)
                setPadding(dp(9), hitInset + textInset, dp(9), hitInset + textInset)
            }
            appearance(chosen)
            setOnCheckedChangeListener { _, checked -> appearance(checked) }
            setOnClickListener {
                for (i in 0 until group.childCount) (group.getChildAt(i) as? RadioButton)?.let { it.isChecked = it === this }
                choose()
            }
        })
    }
    private fun renderDirections() {
        directions.removeAllViews()
        for ((value, name) in listOf(Direction.EXPENSE to "支出", Direction.INCOME to "收入"))
            chip(directions, name, direction == value, if (value == Direction.EXPENSE) controls.expense else controls.income) {
                if (direction != value) { direction = value; renderCategories(); refresh() }
            }
    }
    private fun renderBooks() {
        books.removeAllViews()
        groupLabel(books, "账本")
        ledgers.forEach { ledger -> chip(books, ledger.name, ledger.id == ledgerId) {
            if (ledgerId != ledger.id) { ledgerId = ledger.id; renderCategories(); refresh() }
        } }
        if (ledgers.isEmpty()) books.addView(text("没有可用账本", 14f, red))
    }
    private fun renderCategories() {
        categories.removeAllViews()
        groupLabel(categories, "分类")
        val id = ledgerId
        val type = direction
        if (id == null || type == null) {
            categoryId = null
            categories.addView(text(if (id == null) "请先创建账本" else "选择收支方向后可选分类", 14f, secondary))
            return
        }
        val available = original.categories.filter { it.enabled && it.ledgerId == id && it.direction == type }.sortedBy { it.sortOrder }
        categoryId = selectCaptureCategory(original.categories, id, type, original.draft.categoryHint, categoryId)?.id
        available.forEach { category -> chip(categories, category.name, category.id == categoryId) {
            categoryId = category.id; refresh()
        } }
        if (available.isEmpty()) chip(categories, original.fallbackCategoryName(id, type), true) { }
    }
    private fun groupLabel(flow: ReviewChipFlow, title: String) {
        if (flow.id == View.NO_ID) flow.id = View.generateViewId()
        flow.addView(caption(title).apply {
            labelFor = flow.id; gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, dp(3), 0)
        })
    }
    private fun enteredTime() = occurrence.text.toString().trim().replace(' ', 'T')
    private inner class TimeOption(val candidate: CaptureTimeCandidate, val completion: CaptureTimeCompletion?) :
        Button(this@FloatingReviewForm.context) {
        private val value = completion?.occurrence ?: candidate.value
        private val currentClock = candidate.source == CaptureTimeSource.CURRENT
        private val title = if (currentClock) "使用当前时间" else candidate.source.label + " · "
        private val shownValue = if (currentClock) "" else value.replace('T', ' ')

        init {
            isAllCaps = false; textSize = 14f; typeface = Typeface.DEFAULT
            includeFontPadding = false
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            minWidth = 0; minimumWidth = 0
            minHeight = dp(if (roomyTargets) 48 else 36); minimumHeight = minHeight
            stateListAnimator = null; elevation = 0f
            setPadding(dp(10), dp(4), dp(10), dp(4))
            contentDescription = listOfNotNull(title + shownValue, completion?.hint).joinToString("。")
            setOnClickListener {
                writingCandidate = true
                val choice = if (currentClock) currentTimeChoice(now()) else candidate
                selectedCandidate = choice
                selectedTime = if (currentClock) choice.complete(original.capturedAt) else completion
                val entered = selectedTime?.occurrence ?: choice.value
                occurrence.setText(entered.replace('T', ' '))
                occurrence.setSelection(occurrence.length())
                writingCandidate = false
                timeConfirmed = isValidOccurrence(value)
                refresh()
            }
            paintSelection(false)
        }

        fun paintSelection(chosen: Boolean) {
            if (text.isNotEmpty() && isSelected == chosen) return
            isSelected = chosen
            setTextColor(if (chosen) Color.WHITE else ink)
            background = ripple(shape(if (chosen) chosenTimeFill else field, 0))
            val label = SpannableStringBuilder(title).append(shownValue)
            completion?.generatedRanges?.forEach { range ->
                val start = title.length + range.first
                val end = title.length + range.last + 1
                label.setSpan(ForegroundColorSpan(if (chosen) chosenTimeAmber else amber), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                label.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            text = label
        }
    }
    private fun refresh() {
        val amountMinor = runCatching { Money.parse(amount.text.toString().trim()) }.getOrNull()
        val value = enteredTime()
        val timeValid = isValidOccurrence(value)
        refundOptions?.update(amountMinor, value.takeIf { timeValid })
        val linked = refundOptions?.selectedId != null
        books.visibility = if (linked) GONE else VISIBLE
        categories.visibility = if (linked) GONE else VISIBLE
        val future = timeValid && value > now()
        val timeNeedsChoice = original.requiresTimeChoice && !timeConfirmed
        val timeResolved = timeValid && !future && !timeNeedsChoice
        val generated = selectedTime
        // Selection identifies the clicked evidence, even when two sources complete to the same second.
        // Keep the original evidence separately when an edit changes some of its generated components.
        val chosen = selectedCandidate?.takeIf { (generated?.occurrence ?: it.value) == value }
            ?: timeOptions.singleOrNull()?.candidate?.takeIf { selectedCandidate == null && timeValid && it.value == value }
        timeOptions.forEach { option ->
            option.paintSelection(option.candidate == chosen ||
                chosen?.source == CaptureTimeSource.CURRENT && option.candidate.source == CaptureTimeSource.CURRENT)
        }
        val editable = occurrence.text
        editable.getSpans(0, editable.length, ForegroundColorSpan::class.java).filter { it.foregroundColor == amber }.forEach(editable::removeSpan)
        generated?.generatedRangesFor(value)?.forEach { range ->
            editable.setSpan(ForegroundColorSpan(amber), range.first, range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        timeHint.text = generated?.hintFor(value).orEmpty()
        timeHint.visibility = if (timeHint.text.isEmpty()) GONE else VISIBLE
        val suspectMatches = duplicate != null && amountMinor == duplicate.amountMinor && value.substringBefore('T') == duplicate.day &&
            !(linked && refundOptions?.selectedId == original.duplicateExpenseId)
        duplicateChoice.visibility = if (suspectMatches) VISIBLE else GONE
        if (!suspectMatches && duplicateChoice.isChecked) duplicateChoice.isChecked = false
        val report = SpannableStringBuilder()
        fun issue(keyword: String, message: String, resolved: Boolean, blocking: Boolean) {
            if (report.isNotEmpty()) report.append("\n")
            val start = report.length
            report.append(keyword)
            report.setSpan(ForegroundColorSpan(if (blocking) red else secondary), start, report.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            report.setSpan(StyleSpan(Typeface.BOLD), start, report.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            report.append("  ").append(if (resolved) "已核对" else message)
        }
        val remaining = original.draft.warnings.filterNot { it in original.draft.timeWarnings }
        val amounts = remaining.filter { "金额" in it || "外币" in it || "资金" in it }
        val directions = remaining.filter { it !in amounts && ("方向" in it || "收支" in it) }
        if (amounts.isNotEmpty() || amountMinor == null) issue("金额", amounts.joinToString(" ").ifEmpty { "请填写有效金额" },
            amountEdited && amountMinor != null, amountMinor == null)
        if (directions.isNotEmpty() || direction == null || original.draft.direction == null)
            issue("收支方向", "请对照原图选择收入或支出", direction != null, direction == null)
        if (!timeResolved || original.draft.timeWarnings.isNotEmpty() || original.requiresTimeChoice) issue("交易时间", when {
            future -> "晚于当前时间，请核实日期"
            timeNeedsChoice -> "请点选一个时间或手动修改"
            !timeValid -> "请点选候选或补全日期和时分秒"
            original.draft.preferredTime != null && !timeConfirmed -> "${original.draft.preferredTime?.source?.label}已填入"
            else -> original.draft.timeWarnings.joinToString(" ")
        }, timeResolved && timeConfirmed, !timeResolved)
        remaining.filter { it !in amounts && it !in directions }.forEach { issue("提示", it, false, false) }
        if (original.duplicate == FloatingCaptureDuplicate.ExactImage) issue("已有记录", "相同截图将返回原有账单", false, false)
        if (suspectMatches) issue("疑似重复", "${duplicate?.day} 已有同额账单，请确认是否另记", duplicateChoice.isChecked, !duplicateChoice.isChecked)
        checks.text = report; checks.visibility = if (report.isEmpty()) GONE else VISIBLE
        checks.setPadding(0, dp(4), 0, dp(2))
        val blockers = buildList {
            if (amountMinor == null) add("金额")
            if (direction == null) add("收支方向")
            if (ledgerId == null) add("账本")
            if (!timeResolved) add("交易时间")
            if (suspectMatches && !duplicateChoice.isChecked) add("疑似重复")
            if (refundOptions?.selectionValid == false) add("原支出")
        }
        val resolved = buildList {
            if (original.draft.amount.isBlank() && amountMinor != null) add("金额")
            if (original.draft.direction == null && direction != null) add("收支方向")
            if (timeConfirmed && timeResolved) add("交易时间")
            if (suspectMatches && duplicateChoice.isChecked) add("疑似重复")
        }
        status.text = SpannableStringBuilder().apply {
            if (blockers.isNotEmpty()) {
                append("待核对  ")
                val start = length
                append(blockers.joinToString("、"))
                setSpan(ForegroundColorSpan(red), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(StyleSpan(Typeface.BOLD), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (resolved.isNotEmpty() && blockers.isEmpty()) append(resolved.joinToString("、") + " 已核对")
        }
        status.setPadding(0, dp(4), 0, 0)
        status.visibility = if (status.text.isEmpty() || cramped) GONE else VISIBLE
        confirm.isEnabled = blockers.isEmpty()
        confirm.alpha = if (confirm.isEnabled) 1f else .45f
    }
    fun snapshot(): FloatingCaptureReview = original.copy(ledgerId = ledgerId ?: original.ledgerId, categoryId = categoryId,
        refundParentId = refundOptions?.selectedId,
        selectedTimeCandidate = selectedCandidate, timeConfirmed = timeConfirmed, acknowledgedDuplicate = duplicate?.takeIf { duplicateChoice.isChecked && duplicateChoice.visibility == VISIBLE },
        draft = original.draft.copy(occurrence = enteredTime(), direction = direction,
            amount = amount.text.toString().trim(), note = note.text.toString().trim()))
    fun submit(notification: FloatingCaptureReview?): Boolean {
        refresh()
        if (submitted || !confirm.isEnabled) return false
        val edited = snapshot()
        if (notification != null && (!notification.quickConfirmAllowed || !edited.matchesNotification(notification))) return false
        return try {
            submitted = true
            save(edited, if (notification == null) FloatingCaptureSubmission.PANEL else FloatingCaptureSubmission.NOTIFICATION)
            true
        } catch (e: Exception) {
            submitted = false; error.text = e.message ?: "请检查填写的信息"; error.visibility = VISIBLE; false
        }
    }
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val height = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.AT_MOST)
            MeasureSpec.makeMeasureSpec(minOf(MeasureSpec.getSize(heightMeasureSpec), dp(640)), MeasureSpec.AT_MOST)
        else heightMeasureSpec
        super.onMeasure(widthMeasureSpec, height)
    }

    fun fit(compact: Boolean) {
        cramped = compact
        status.visibility = if (status.text.isEmpty() || compact) GONE else VISIBLE
        heading.visibility = if (compact) GONE else VISIBLE
        setPadding(dp(14), if (compact) 0 else dp(10), dp(14), if (compact) 0 else dp(8))
        actions.setPadding(0, if (compact) 0 else dp(6), 0, 0)
    }
    private fun finishEditing() { windowInsetsController?.hide(WindowInsets.Type.ime()); requestFocus() }
    fun back() {
        if (findFocus() is EditText || rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true) finishEditing() else cancel()
    }
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) back()
            return true
        }
        return super.dispatchKeyEvent(event)
    }
}
