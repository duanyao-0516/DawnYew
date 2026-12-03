package com.dawnyew.platform.ocr

import com.dawnyew.core.OcrTextBlock

/** A recommendation section is outside this receipt, including payment badges printed on its cards. */
internal object ReceiptBodyRegions {
    private val recommendation = setOf("猜你喜欢", "为你推荐", "为您推荐", "相关推荐", "推荐商品", "商品推荐", "相似商品", "热销推荐", "看了又看", "广告推荐")

    fun promotions(blocks: List<OcrTextBlock>): Set<OcrTextBlock> {
        val boundaries = blocks.withIndex().filter { (_, block) ->
            block.confidence in .85f..1f && block.text.trim().trimEnd('：', ':') in recommendation
        }
        if (boundaries.isEmpty()) return emptySet()
        fun top(block: OcrTextBlock) = block.polygon.takeIf { it.size == 4 && it.all { p -> p.y.isFinite() } }?.minOf { it.y }
        val firstY = boundaries.mapNotNull { top(it.value) }.minOrNull()
        val firstIndex = boundaries.minOf { it.index }
        return blocks.withIndex().filter { (i, block) ->
            val y = top(block)
            if (firstY != null && y != null) y >= firstY else i >= firstIndex
        }.mapTo(mutableSetOf()) { it.value }
    }
}
