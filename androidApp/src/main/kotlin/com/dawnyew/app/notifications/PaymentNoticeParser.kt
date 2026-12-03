package com.dawnyew.app.notifications

import com.dawnyew.app.notificationbooking.BankNotificationPackages
import com.dawnyew.core.Direction
import com.dawnyew.core.NotificationMoneyAction
import com.dawnyew.core.NotificationSource
import com.dawnyew.core.Sha256
import com.dawnyew.core.deferredOrderPlatforms
import java.text.Normalizer

internal data class ParsedNotice(
    val action: NotificationMoneyAction,
    val direction: Direction?,
    val amountMinor: Long?,
    val currency: String?,
    val date: String?,
    val time: String?,
    val merchant: String?,
    val accountTail: String?,
    val issuer: String,
    val referenceNamespace: String?,
    val referenceDigest: String?,
    val referenceAccountScope: String?,
    val orderPlatform: String? = null,
    val orderAccountScope: String? = null,
    val orderReference: String? = null,
) {
    val occurrence: String? get() = listOfNotNull(date, time).takeIf { it.isNotEmpty() }?.joinToString("T")
}

/** Called only after the listener has verified the opted-in package, signer and profile. Each call is one message. */
internal object PaymentNoticeParser {
    private val splitClauses = Regex("""[;；。!！\n\r]|,(?![0-9])|(?<![0-9]),""")
    private val forbidden = Regex(
        """验证码|动态(?:码|口令)|校验码|密码|登录|登陆|https?://|www\.|链接|加(?:微信|客服)|安全账户|解冻|""" +
            """请.{0,12}(?:拨打|联系|致电|转账|汇款|验证)|(?:若|如)非本人|(?:若|如)(?:果)?(?:您)?(?:支付|到账|扣款|转账)|""" +
            """失败|未成功|未支付|未到账|未入账|尚未|退回处理中|处理中|进行中|请求|(?:已)?申请|待(?:确认|支付|入账|扣款|还款|到账|领取)|""" +
            """未完成|不成功|(?:未|不|没有)(?:重复)?(?:扣款|扣费|代扣|续费)|(?:暂停|取消|关闭)(?:扣费|代扣|续费)|预计|即将|将于|将从|预约|计划|预授权|已撤销|已取消|撤回|冲正|""" +
            """演示|测试消息|伪造|谎称|诈骗|虚假|红包雨|优惠券|领取红包|账单日|最低还款额|累计(?:收款|消费)|交易汇总"""
    )
    private val payment = Regex("""(?:扣款|扣费|支付|付款|代扣|续费|消费)(?:已)?成功|已(?:成功)?(?:扣款|扣费|支付|付款|代扣|续费)|成功(?:扣款|扣费|支付|付款)|消费支出|已支出""")
    private val receipt = Regex("""(?:收款|入账|到账)(?:已)?成功|已(?:成功)?(?:到账|入账|收款)|(?:工资|收款)到账|成功(?:到账|入账)""")
    private val bankDebit = Regex("""(?:消费|支出|扣收|扣款)(?:金额)?\s*[:为]?\s*(?:人民币|CNY|RMB)\s*\d""", RegexOption.IGNORE_CASE)
    private val bankCredit = Regex("""(?:收入|入账|存入|到账)(?:金额)?\s*[:为]?\s*(?:人民币|CNY|RMB)\s*\d""", RegexOption.IGNORE_CASE)
    private val bankAccount = Regex("""(?:尾号|尾数|末四位)\s*[:为]?\s*\d{4}(?!\d)""")
    private val special = listOf(
        "退款" to NotificationMoneyAction.REFUND, "退货款" to NotificationMoneyAction.REFUND,
        "转账" to NotificationMoneyAction.TRANSFER, "转帐" to NotificationMoneyAction.TRANSFER,
        "汇款" to NotificationMoneyAction.TRANSFER, "还款" to NotificationMoneyAction.REPAYMENT,
    )
    private val specialSettled = Regex("""(?:退款|退货款|转账|转帐|汇款|还款)(?:已)?(?:成功|到账|入账|完成)|(?:已成功|成功)(?:退款|汇款|还款|转账)""")
    private val alipayTitle = Regex("""(?:支付宝(?:支付|通知|消息|账单|服务通知|交易提醒)?|(?:账户|交易|动账|收支|到账|收款|转账|扣款|支付|付款|退款|还款)(?:提醒|通知)|(?:自动|服务|信用卡|花呗)?(?:扣款|支付|收款|付款|退款|转账|还款)(?:已)?成功)""")
    private val wechatTemplate = Regex("""^(?:微信支付凭证|微信支付收款凭证|微信收款到账通知|收款到账通知|微信支付扣款凭证)(?:[\s:;]|$)""")
    private val debitTitle = Regex("""(?:支付宝|微信支付)?(?:自动扣款|自动扣费|自动续费|免密支付|代扣|扣费)(?:成功|通知|提醒|凭证)""")
    private val debitReceipt = Regex("""^(?:微信支付)?(?:自动扣费凭证|自动扣款凭证|扣费凭证|扣费服务通知|免密支付凭证)(?:[\s:;]|$)""")
    private val terminalDebit = Regex("""(?:自动|免密)?(?:扣费|代扣|支付|扣款|续费)(?:已)?成功""")
    private val inboxField = Regex("""^(交易|扣费|扣款|支付|付款|代扣|实际扣费|实际扣款|实付)(金额|时间|日期|状态)|^(商家(?:名称)?|商户(?:名称)?|收款方|支付宝交易号|支付账户|订单平台|平台账户ID|平台订单号)(?=\s*:)""")
    private val walletSummary = Regex("""\[\d+条\]|共\s*[\d一二两三四五六七八九十]+\s*(?:笔交易|笔扣款|条消息)""")

    internal fun unsafeWalletPreview(value: String): Boolean {
        val normalized = normalize(value) ?: return true
        return forbidden.containsMatchIn(normalized) || walletSummary.containsMatchIn(normalized)
    }

    /** InboxStyle can also contain unrelated historical messages. Only join distinct rows of one receipt. */
    internal fun walletReceiptLines(lines: List<String>): String? {
        if (lines.size !in 1..12) return null
        val keys = mutableSetOf<String>()
        for (line in lines) {
            val row = normalize(line) ?: return null
            if (row.length !in 1..240 || row.any { it == '\r' || it == '\n' }) return null
            val key = when {
                terminalDebit.matches(row) -> "状态"
                debitReceipt.matches(row) || wechatTemplate.matches(row) -> "凭证"
                else -> {
                    val parts = row.split(':', limit = 2)
                    if (parts.size != 2 || parts.last().isBlank()) return null
                    val field = inboxField.find(row) ?: return null
                    if (row.take(field.value.length) != parts.first().trim()) return null
                    field.groupValues[2].ifEmpty { if (field.value.startsWith("商") || field.value == "收款方") "商户" else field.value }
                }
            }
            if (!keys.add(key)) return null
        }
        return lines.joinToString("\n").takeIf { "金额" in keys }
    }
    private val bankSenders = mapOf(
        "95555" to "招商银行", "95588" to "中国工商银行", "95533" to "中国建设银行",
        "95566" to "中国银行", "95599" to "中国农业银行", "95559" to "交通银行",
        "95561" to "兴业银行", "95528" to "上海浦东发展银行",
    )
    private val smsMarkers = bankSenders.values.associateBy { it }.toMutableMap().apply {
        put("浙商银行", "浙商银行")
        putAll(mapOf("工商银行" to "中国工商银行", "建设银行" to "中国建设银行", "农业银行" to "中国农业银行", "浦发银行" to "上海浦东发展银行"))
    }
    private val smsMarker = Regex("""(?:^|$)(?:【|\[)([^】\]]{2,12})(?:】|\])|(?:【|\[)([^】\]]{2,12})(?:】|\])$""")
    private val merchantField = Regex("""^(?:商户(?:名称)?|商家(?:名称)?|收款方)\s*:\s*([\p{L}\p{N}·（）() ·&_-]{1,40})$""")
    private val sensitiveLabel = Regex("""\d(?:[ -]?\d){6,}|账户|卡号|支付宝账号|手机|住址|地址|身份证""")
    private val tailField = Regex("""(?:尾号|尾数|末四位)\s*[:为]?\s*(\d{4})(?!\d)""")
    private val fullAccount = Regex("""^(?:交易账户|支付账户|入账账户|银行账号|银行卡号)\s*:\s*(\d{12,32})$""")
    private val alipayRef = Regex("""^支付宝交易(?:流水)?号\s*:\s*([0-9]{16,40})$""")
    private val bankRef = Regex("""^银行(?:交易)?流水号\s*:\s*([A-Za-z0-9]{10,48})$""")

    fun parse(source: NotificationSource, packageName: String, title: String?, text: String?): ParsedNotice? {
        if (title.orEmpty().length > 160 || text.isNullOrBlank() || text.length > 4096) return null
        val heading = normalize(title.orEmpty()) ?: return null
        val body = normalize(text) ?: return null
        if (forbidden.containsMatchIn(heading) || forbidden.containsMatchIn(body)) return null
        val issuer = when (source) {
            NotificationSource.ALIPAY -> "支付宝".takeIf { packageName == "com.eg.android.AlipayGphone" &&
                (alipayTitle.matches(heading) || !heading.startsWith("微信") && debitTitle.matches(heading)) }
            NotificationSource.WECHAT -> "微信支付".takeIf { packageName == "com.tencent.mm" &&
                (heading == it || heading.startsWith(it) && debitTitle.matches(heading)) &&
                (wechatTemplate.containsMatchIn(body) || debitReceipt.containsMatchIn(body)) }
            NotificationSource.BANK -> BankNotificationPackages.issuerName(packageName)
            NotificationSource.SMS -> smsIssuer(heading, body)
        } ?: return null
        val clauses = splitClauses.split(body).map { it.trim() }.filter { it.isNotEmpty() }
        // Text inside a merchant name, order identifier, or other metadata must never describe the movement.
        val transactionFields = clauses.filterNot(platformOrderLabel::containsMatchIn)
        val semantic = transactionFields.filterNot { merchantField.matches(it) || it.startsWith("商户订单号") }.joinToString("\n")
        val status = if (source == NotificationSource.SMS) semantic else "$heading\n$semantic"
        val isBank = source == NotificationSource.SMS || source == NotificationSource.BANK
        val action = action(status, isBank) ?: return null
        val walletDebit = action == NotificationMoneyAction.PAYMENT && (source == NotificationSource.ALIPAY || source == NotificationSource.WECHAT)
        val money = NoticeMoney.read(transactionFields, domesticWalletDebit = walletDebit)
        val (date, time) = NoticeOccurrence.read(transactionFields)
        val direction = when (action) {
            NotificationMoneyAction.PAYMENT -> Direction.EXPENSE
            NotificationMoneyAction.RECEIPT -> Direction.INCOME
            else -> null
        }
        val ordinary = direction != null
        val refPattern = when {
            !ordinary -> null // A refund/transfer can repeat the original payment's identifier.
            source == NotificationSource.ALIPAY -> alipayRef
            source == NotificationSource.BANK -> bankRef
            else -> null
        }
        val ref = refPattern?.let { matchUnique(clauses, it) }
        val space = if (ref == null) null else if (source == NotificationSource.ALIPAY) "alipay.transaction" else "bank.transaction"
        val account = if (ref != null) matchUnique(clauses, fullAccount) else null
        val tail = tailField.findAll(body).map { it.groupValues[1] }.distinct().toList().singleOrNull()
        val order = if (walletDebit) platformOrder(text) else null
        return ParsedNotice(action, direction, money.amountMinor, money.currency, date, time,
            matchUnique(clauses, merchantField)?.takeUnless(sensitiveLabel::containsMatchIn),
            tail, issuer, space, ref?.let { hash("$issuer|$space|$it") },
            account?.takeIf { !tailField.containsMatchIn(body) || tail == it.takeLast(4) }?.let { hash("$issuer|account|$it") },
            order?.platform, order?.account, order?.number)
    }

    private data class PlatformOrder(val platform: String, val account: String, val number: String)
    private val platformOrderLabel = Regex("""^(订单平台|平台账户ID|平台订单号)\s*[:：]""")
    private val orderAccount = Regex("""[A-Za-z0-9_-]{6,64}""")
    private val orderNumber = Regex("""[A-Za-z0-9_-]{8,64}""")

    private fun platformOrder(raw: String): PlatformOrder? {
        // Use the original ASCII identifiers. NFKC can turn a different full-width identifier into a match.
        val fields = mutableMapOf<String, String>()
        for (line in splitClauses.split(raw)) {
            val row = line.trim()
            val label = platformOrderLabel.find(row) ?: continue
            if (fields.put(label.groupValues[1], row.drop(label.value.length).trim()) != null) return null
        }
        val platform = fields["订单平台"]?.takeIf { it in deferredOrderPlatforms } ?: return null
        val account = fields["平台账户ID"]?.takeIf(orderAccount::matches) ?: return null
        val number = fields["平台订单号"]?.takeIf(orderNumber::matches) ?: return null
        return PlatformOrder(platform, hash(account), hash(number))
    }

    private fun normalize(value: String): String? {
        if (value.any { Character.getType(it) == Character.FORMAT.toInt() || it.isISOControl() && it !in "\r\n\t" }) return null
        return Normalizer.normalize(value, Normalizer.Form.NFKC).trim()
    }

    private fun smsIssuer(heading: String, body: String): String? {
        val sender = bankSenders[heading]
        val markers = smsMarker.findAll(body).map { it.groupValues[1].ifEmpty { it.groupValues[2] } }.toList()
        if (markers.any { it !in smsMarkers }) return null
        return (markers.mapNotNull(smsMarkers::get) + listOfNotNull(sender)).distinct().singleOrNull()
    }

    private fun action(text: String, bank: Boolean): NotificationMoneyAction? {
        val debit = payment.containsMatchIn(text) || bank && bankAccount.containsMatchIn(text) && bankDebit.containsMatchIn(text)
        val credit = receipt.containsMatchIn(text) || bank && bankAccount.containsMatchIn(text) && bankCredit.containsMatchIn(text)
        val specials = special.filter { it.first in text }.map { it.second }.distinct()
        if (specials.isNotEmpty()) return specials.singleOrNull()?.takeIf { specialSettled.containsMatchIn(text) || it == NotificationMoneyAction.REFUND && credit }
        if (debit == credit) return null
        return if (debit) NotificationMoneyAction.PAYMENT else NotificationMoneyAction.RECEIPT
    }

    private fun matchUnique(clauses: List<String>, pattern: Regex): String? =
        clauses.mapNotNull { pattern.matchEntire(it)?.groupValues?.get(1)?.trim() }.distinct().singleOrNull()

    private fun hash(value: String): String = Sha256.hex(value.encodeToByteArray())
}
