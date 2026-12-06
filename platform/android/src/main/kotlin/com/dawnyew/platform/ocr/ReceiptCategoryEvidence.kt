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

    // Apply these to the payee or purchased names only. A route destination, coupon, or ad
    // can name the same shops and foods without being the purchase.
    private val snackShop = Regex("""零食|零拾食品|茶饮|奶茶|咖啡(?:店|馆|有限|[（(]|$)|水果(?:店|铺)|(?:^|\s)(?:M\s*Stand|星巴克)(?:\s*[（(]|$)""", RegexOption.IGNORE_CASE)
    private const val SNACK = "零食|薯片|饼干|坚果|糖果|巧克力|冰淇淋|冰激凌"
    private const val DRINK = "饮品|饮料|奶茶|拿铁|咖啡|(?:冰|热)美式|卡布奇诺|柠檬茶|奶盖茶|红茶|绿茶|乌龙茶|酸奶|果汁|橙汁|椰汁|可乐|汽水|气泡水|矿泉水"
    private const val FRUIT = "草莓|蓝莓|猕猴桃|西瓜|芒果|台芒|鲜果|葡萄|蜜桃|车厘子|香蕉|柑橘|橙子|苹果"
    // Require a food name or serving/quantity suffix. An embedded brand, colour or flavour alone
    // doesn't identify the item ("苹果 AirPods", "咖啡色毛衣", "草莓味牙膏").
    private val snackFood = Regex("""(?:$SNACK|$DRINK|$FRUIT)\s*(?=$|[（(【]|(?:单粒|切块|果切|大果|小果|无糖|少冰|大杯|中杯|小杯|礼盒|家庭装)(?:$|[ (（])|\d+(?:\.\d+)?\s*(?:[kK]?[gG]|[mM][lL]|克|千克|毫升|袋|盒|杯|粒|支|瓶|个)(?:$|[ (（装]))""")
    private val nonFoodOrMeal = Regex("""(?:咖啡|奶茶)(?:机|杯垫|壶|滤|器|券|色)|手机|电脑|耳机|充电|数据线|玩具|模型|香水|香薰|洗发|牙膏|果蔬清洗|炒饭|套餐|盖饭|拌面|牛肉面|汉堡""")

    fun isSnackPurchase(merchant: String?, items: List<String>): Boolean {
        if (items.any { nonFoodOrMeal.containsMatchIn(it) || menuProduct.matches(it) && !it.contains("奶茶") }) return false
        if (items.isNotEmpty()) return items.all { snackFood.containsMatchIn(it) }
        return merchant != null && snackShop.containsMatchIn(merchant) && !nonFoodOrMeal.containsMatchIn(merchant)
    }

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
                name.startsWith("商品") && isSnackPurchase(null, listOf(value)) -> CaptureCategoryHint.SNACKS
                !name.startsWith("商品") && isSnackPurchase(value, emptyList()) -> CaptureCategoryHint.SNACKS
                diningMerchant.containsMatchIn(value) || diningBrand.containsMatchIn(value) ||
                    (name.startsWith("商品") && menuProduct.matches(value)) -> CaptureCategoryHint.DINING
                else -> null
            }
        }).distinct().singleOrNull()
    }
}
