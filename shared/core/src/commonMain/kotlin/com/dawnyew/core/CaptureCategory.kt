package com.dawnyew.core

/** Receipt semantics only. A hint never establishes the direction of a transaction. */
enum class CaptureCategoryHint(val direction: Direction, vararg names: String) {
    DINING(Direction.EXPENSE, "餐饮", "餐饮美食", "美食", "餐费", "餐饮支出"),
    SNACKS(Direction.EXPENSE, "零食", "零食饮品", "饮品", "饮料", "鲜果", "水果"),
    SHOPPING(Direction.EXPENSE, "购物", "日用百货", "购物消费"),
    TRANSPORT(Direction.EXPENSE, "交通", "交通出行", "交通费"),
    HOUSING(Direction.EXPENSE, "居住", "住房", "生活缴费"),
    ENTERTAINMENT(Direction.EXPENSE, "娱乐", "休闲娱乐"),
    MEDICAL(Direction.EXPENSE, "医疗", "医疗健康"),
    EDUCATION(Direction.EXPENSE, "教育", "教育培训"),
    SALARY(Direction.INCOME, "工资", "工资薪酬", "薪资"),
    BONUS(Direction.INCOME, "奖金", "绩效奖金"),
    INVESTMENT_INCOME(Direction.INCOME, "理财收益", "投资收益", "利息收入", "收益", "投资理财");

    val categoryNames = names.toList()
}

/** Shared by screenshot editors and instant-save entry points. Disabled categories stay disabled. */
fun selectCaptureCategory(
    categories: List<Category>, ledgerId: String?, direction: Direction?, hint: CaptureCategoryHint?,
    selectedCategoryId: String? = null,
): Category? {
    if (ledgerId == null || direction == null) return null
    val eligible = categories.filter { it.enabled && it.ledgerId == ledgerId && it.direction == direction }
        .sortedWith(compareBy<Category> { it.sortOrder }.thenBy { it.id })
    eligible.firstOrNull { it.id == selectedCategoryId }?.let { return it }
    if (hint?.direction == direction) {
        for (name in hint.categoryNames) eligible.firstOrNull { it.name == name }?.let { return it }
    }
    val fallback = if (direction == Direction.INCOME) "其他收入" else "其他支出"
    return eligible.firstOrNull { it.name == fallback } ?: eligible.firstOrNull()
}
