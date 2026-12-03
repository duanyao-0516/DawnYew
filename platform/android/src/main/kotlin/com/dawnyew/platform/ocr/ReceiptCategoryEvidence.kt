package com.dawnyew.platform.ocr

import com.dawnyew.core.CaptureCategoryHint
import com.dawnyew.core.OcrTextBlock

/** Only values attached to recognized receipt fields can propose a category. */
internal object ReceiptCategoryEvidence {
    private val label = Regex("""^(账单分类|交易分类|商户全称|商户名称|收款方全称|收款方|商品说明|商品名称|商品|交易类型)(?:\s*[:：]\s*|\s+|$)(.*)$""")
    private val diningMerchant = Regex("""餐饮(?:管理|服务|有限|集团|股份|店|公司|$)|(?:餐厅|餐馆|饭馆|面馆|火锅店|咖啡馆|奶茶店|面包店)(?:[（(]|$)""")
    private const val DISH_PREFIX = "(?:阳光|招牌|手工|经典|特色|香辣|红烧|清汤|番茄|西红柿|鸡蛋|牛肉|肥牛|兰州|重庆|武汉)"
    private const val DISH = "(?:肥牛面|牛肉面|鸡蛋面|热干面|拉面|拌面|刀削面|炸酱面|小面|面条|盖浇饭|炒饭|饺子|馄饨|麻辣烫|奶茶|汉堡|便当)"
    private val menuProduct = Regex(
        """(?:(?:堂食|外带|外卖)\s*[:：]?\s*)?(?:${DISH_PREFIX}{0,4}${DISH}|面|餐饮)(?:套餐)?""" +
            """(?:\s*[（(]?(?:大|中|小)(?:份|碗|杯)[）)]?)?(?:\s*(?:[×xX*]\s*\d{1,2}|\d{1,2}(?:份|碗|杯)))?""" +
            """(?:\s*[（(]?(?:堂食|外带)[）)]?)?"""
    )
    // A point-of-sale product description may begin with a chain's trading name and branch.
    private val diningBrand = Regex("""^(?:蘭味兰州|兰味兰州|遇见小面)(?:[（(]|\s*[-－]|$)""")
    private val investmentIncome = Regex("""(?:收益发放|理财收益|投资收益|利息入账|利息收入|利息结算)(?:[）)]|$)""")

    fun suggest(blocks: List<OcrTextBlock>, diningOrder: Boolean = false): CaptureCategoryHint? {
        val eligible = blocks.filter { it.confidence in .85f..1f }
        val fields = eligible.mapNotNull { block ->
            val match = label.matchEntire(block.text.trim()) ?: return@mapNotNull null
            val name = match.groupValues[1]
            val inline = match.groupValues[2].trim()
            val value = inline.ifEmpty {
                // Require one value occupying this label's row. Never take the next line or an ad.
                blocks.singleOrNull { it !== block && PaymentScreenshotParser.sameRow(block, it) }
                    ?.takeIf { it.confidence in .85f..1f }?.text?.trim().orEmpty()
            }
            name to value.takeIf { it.length in 1..96 }.orEmpty()
        }
        val stated = fields.filter { (name, _) -> name == "账单分类" || name == "交易分类" }
        if (stated.isNotEmpty()) {
            val value = stated.map { it.second.trimEnd('>', '›', '〉', '》', '»', ' ') }.distinct().singleOrNull()
            return CaptureCategoryHint.entries.singleOrNull { value in it.categoryNames }
        }
        return (listOfNotNull(CaptureCategoryHint.DINING.takeIf { diningOrder }) + fields.mapNotNull { (name, value) ->
            when {
                investmentIncome.containsMatchIn(value) && (name.startsWith("商品") || name == "交易类型") ->
                    CaptureCategoryHint.INVESTMENT_INCOME
                name == "交易类型" -> null
                diningMerchant.containsMatchIn(value) || diningBrand.containsMatchIn(value) ||
                    (name.startsWith("商品") && menuProduct.matches(value)) -> CaptureCategoryHint.DINING
                else -> null
            }
        }).distinct().singleOrNull()
    }
}
