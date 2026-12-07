package com.dawnyew.app.capture

import android.content.Context
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.TextView
import com.dawnyew.core.Money
import com.dawnyew.core.RefundExpenseCandidate
import com.dawnyew.core.forRefund

/** Lives inside the existing secure review window, including while the user changes the refund amount. */
internal class FloatingRefundOptions(
    context: Context,
    private val review: FloatingCaptureReview,
    private val ink: Int,
    private val onSelectionChanged: () -> Unit,
) : LinearLayout(context) {
    var selectedId: String? = review.refundParentId
        private set
    var selectionValid = false
        private set
    private var page = 0
    private val pageSize = 3
    private var filter: Pair<Long?, String?>? = null
    private var options = emptyList<RefundExpenseCandidate>()

    init { orientation = VERTICAL }

    fun update(amount: Long?, occurrence: String?) {
        val key = amount to occurrence
        if (key == filter) return
        filter = key
        options = review.refundExpenses.forRefund(amount, occurrence, review.draft.merchant)
        page = options.indexOfFirst { it.expense.id == selectedId }.coerceAtLeast(0) / pageSize
        render()
    }

    private fun render() {
        removeAllViews()
        val selected = options.find { it.expense.id == selectedId }
        selectionValid = selectedId == null || selected != null
        choice("不关联，记为收入", null)
        val start = page * pageSize
        val shown = options.subList(start, minOf(start + pageSize, options.size))
        if (selected != null && selected !in shown) showExpense(selected)
        shown.forEach(::showExpense)
        if (!selectionValid || options.isEmpty()) addView(TextView(context).apply {
            text = if (!selectionValid) "已选原支出不再符合条件，请重新选择。" else "暂无符合金额和时间的原支出。"
            setTextColor(ink)
            textSize = 13f
        })
        if (options.size > pageSize) addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER
            for ((label, step) in listOf("上一页" to -1, "下一页" to 1)) addView(Button(context).apply {
                text = label
                isEnabled = (page + step) in 0..(options.lastIndex / pageSize)
                setOnClickListener { page += step; render() }
            })
        })
    }

    private fun showExpense(option: RefundExpenseCandidate) {
        val entry = option.expense
        val details = listOfNotNull(option.ledgerName, review.categories.find { it.id == entry.categoryId }?.name,
            entry.occurrence.replace('T', ' '), "¥${Money.format(entry.amountMinor)}", option.merchantName,
            entry.note.takeIf { it.isNotBlank() }).distinct().joinToString(" · ")
        choice(if (option.remainingMinor == entry.amountMinor) details else
            "$details · 可退 ¥${Money.format(option.remainingMinor)}", entry.id)
    }

    private fun choice(label: String, id: String?) {
        addView(RadioButton(context).apply {
            text = label
            textSize = 14f
            setTextColor(ink)
            isChecked = id == selectedId
            setOnClickListener {
                if (selectedId != id) {
                    selectedId = id
                    render()
                    onSelectionChanged()
                }
            }
        })
    }
}
