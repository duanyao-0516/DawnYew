package com.dawnyew.app.notifications

import com.dawnyew.core.Money
import java.util.Currency
import java.util.Locale

internal data class NoticeMoney(val amountMinor: Long?, val currency: String?) {
    companion object {
        private const val unit = """人民币元|人民币|CNY|RMB|美元|美金|USD|US\$|港币|港元|HKD|HK\$|日元|日圆|JPY|欧元|EUR|英镑|GBP|澳元|AUD|加元|CAD|新加坡元|SGD|韩元|KRW|台币|新台币|TWD|[A-Z]{3}|[¥$€£]|元|圆"""
        private val number = Regex("""(?<![A-Za-z0-9.,])(?:($unit)\s*)?([+−-]?[0-9]+(?:[,.][0-9]+)*)(?:\s*($unit))?(?![A-Za-z0-9.,])""", RegexOption.IGNORE_CASE)
        private val validAmount = Regex("""(?:[0-9]+|[0-9]{1,3}(?:,[0-9]{3})+)(?:\.[0-9]{1,2})?""")
        private val amountField = Regex("""实际人民币结算金额|人民币实际结算金额|(?:实付|实扣|实际(?:支付|付款|扣款|扣费|到账|结算))[人民币]*(?:金额)?|(?:交易|结算|扣款|扣费|续费|收款|到账|支付|付款|收入|支出|转账|还款|退款|代扣|消费)金额|(?:消费|付款|已收款|扣款|扣费|续费|代扣|支付|转账|还款|退款|入账|到账|收入|支出|存入|扣收)(?:已)?(?:成功)?""")
        private val foreignContext = Regex("""境外|跨境|海外|原币|外币|汇率|换汇|外汇|折算|币种|美元|美金|港[币元]|日[元币圆]|欧元|英镑|澳[元币]|澳门[元币]|新加坡元|新西兰元|加[元币]|韩元|台币|新台币|泰铢|马币|卢布|卢比|法郎|[€£$]""")
        private val isoCurrency = Regex("""(?<![a-zA-Z])[a-zA-Z]{3}(?![a-zA-Z])""")
        private val secondary = Regex("""(?:可用|账户|账面)?余额|剩余|额度|原(?:币|价|交易金额)|订单(?:总额|金额)|优惠|抵扣|折扣|立减|手续费|利息|汇率|折算|参考|积分|累计""")
        private val settlement = Regex("""实付|实扣|实际(?:人民币)?(?:支付|付款|扣款|结算)|人民币实际结算|结算金额""")
        private val gateSuffix = Regex("""[\s:为共计合计人民币]*""")

        internal fun read(clauses: List<String>, domesticWalletDebit: Boolean = false): NoticeMoney {
            data class Candidate(val code: String?, val minor: Long?, val settled: Boolean)
            val actual = mutableListOf<Candidate>()
            var containsOtherCurrency = false
            val acceptsYuan = domesticWalletDebit && clauses.none { clause ->
                foreignContext.containsMatchIn(clause) || isoCurrency.findAll(clause).any { token ->
                    val code = token.value.uppercase(Locale.ROOT)
                    code != "CNY" && runCatching { Currency.getInstance(code) }.isSuccess
                }
            }
            for (clause in clauses) {
                for (m in number.findAll(clause)) {
                    val prefix = clause.substring(0, m.range.first)
                    val first = m.groupValues[1]
                    val last = m.groupValues[3]
                    val codes = listOf(first, last).mapNotNull(::code).distinct()
                    if (codes.any { it != "CNY" }) containsOtherCurrency = true
                    if (first.isEmpty() && last.isEmpty() && !prefix.endsWith("金额:")) continue
                    val label = amountField.findAll(prefix).lastOrNull()
                    val auxiliary = secondary.findAll(prefix).lastOrNull()
                    if (auxiliary != null && (label == null || auxiliary.range.last >= label.range.last)) continue
                    // Original amount, the account balance, and fees may appear immediately before their currency.
                    if (label != null && secondary.findAll(prefix).any { it.range.last >= label.range.first }) continue
                    val residue = if (label != null) prefix.substring(label.range.last + 1) else prefix
                    if (!gateSuffix.matches(residue)) continue
                    val value = m.groupValues[2]
                    val minor = if (validAmount.matches(value)) runCatching { Money.parse(value.replace(",", "")) }.getOrNull() else null
                    val code = if (acceptsYuan && label != null && first.isEmpty() && last == "元") "CNY" else codes.singleOrNull()
                    actual += Candidate(code, minor, settlement.containsMatchIn(prefix))
                }
            }
            if (actual.isEmpty()) return NoticeMoney(null, null)
            val codes = actual.map { it.code }.distinct()
            val cny = actual.filter { it.code == "CNY" }
            if (cny.isEmpty()) return NoticeMoney(null, codes.singleOrNull())
            if (actual.any { it.code == null } || containsOtherCurrency && cny.any { !it.settled } ||
                cny.any { it.minor == null }) return NoticeMoney(null, null)
            val value = cny.map { it.minor }.distinct().singleOrNull() ?: return NoticeMoney(null, null)
            return NoticeMoney(value, "CNY")
        }

        private fun code(unit: String): String? = when (val value = unit.uppercase(Locale.ROOT)) {
            "", "元", "圆", "¥", "$" -> null
            "人民币", "人民币元", "CNY", "RMB" -> "CNY"
            "美元", "美金", "USD", "US$" -> "USD"
            "港币", "港元", "HKD", "HK$" -> "HKD"
            "日元", "日圆", "JPY" -> "JPY"
            "欧元", "EUR", "€" -> "EUR"
            "英镑", "GBP", "£" -> "GBP"
            "澳元", "AUD" -> "AUD"
            "加元", "CAD" -> "CAD"
            "新加坡元", "SGD" -> "SGD"
            "韩元", "KRW" -> "KRW"
            "新台币", "台币", "TWD" -> "TWD"
            else -> value
        }
    }
}
