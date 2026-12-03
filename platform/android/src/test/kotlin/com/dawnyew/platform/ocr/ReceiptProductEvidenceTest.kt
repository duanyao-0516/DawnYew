package com.dawnyew.platform.ocr

import com.dawnyew.core.OcrPoint
import com.dawnyew.core.OcrTextBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReceiptProductEvidenceTest {
    private fun line(text: String, x: Int, y: Int, width: Int = 80, confidence: Float = .99f) =
        OcrTextBlock(text, confidence, listOf(OcrPoint(x.toFloat(), y.toFloat()), OcrPoint(x + width.toFloat(), y.toFloat()),
            OcrPoint(x + width.toFloat(), y + 20f), OcrPoint(x.toFloat(), y + 20f)))

    private val summary = line("实付款", 8, 230)
    private val retail = RetailPaymentEvidence(13256, listOf(summary), true, "松树官方店")
    private val enter = line("进店>", 410, 55)
    private val title = line("适用便携电源..", 135, 115, 140, .91f)
    private val price = line("到手￥132.56", 360, 114)
    private val spec = line("数量 ×1, 230W", 136, 143)
    private val card = listOf(enter, line("88折", 18, 115), title, price, spec, summary)

    @Test fun usesTitleOnTheItemRowAndSpecificationBeneathIt() {
        assertEquals("适用便携电源…（230W）", ReceiptProductEvidence.read(card.reversed(), retail, null))
        assertEquals("手机支架（230W）", ReceiptProductEvidence.read(card - title + title.copy(text = "手机支架"), retail, null))
        assertEquals("适用便携电源…", ReceiptProductEvidence.read(card - spec + spec.copy(text = "数量×2"), retail, null))
    }

    @Test fun skipsCompetingItemsAdvertsPrivateDetailsAndDisconnectedRows() {
        for (blocks in listOf(
            card + price.copy(text = "到手￥10.50"),
            card - spec + line("数量 ×1", 136, 206),
            card - price + line("到手￥132.56", 350, 270),
            card - title + title.copy(text = "收货地址：楼栋302"),
            card - title + title.copy(text = "申请退款"),
            card - title + title.copy(confidence = .69f),
        )) assertNull(ReceiptProductEvidence.read(blocks, retail, null))
        assertNull(ReceiptProductEvidence.read(card, retail.copy(shoppingOrder = false), null))
        assertNull(ReceiptProductEvidence.read(card, retail.copy(amount = null), null))
    }

    @Test fun readsExplicitProductFieldsOnReceipts() {
        val field = line("商品", 10, 115)
        val name = line("番茄牛肉面", 160, 115)
        val receipt = listOf(line("支付时间", 10, 82), field, name, line("商户全称", 10, 147))
        assertEquals("番茄牛肉面", ReceiptProductEvidence.read(receipt, null, null))
        assertNull(ReceiptProductEvidence.read(receipt + name.copy(text = "另一个值"), null, null))
        assertNull(ReceiptProductEvidence.read(receipt - name + name.copy(text = "订单号123456789012"), null, null))
        assertNull(ReceiptProductEvidence.read(receipt - name + name.copy(text = "扫码领红包"), null, null))
    }

    @Test fun readsOneDiningItemPairedWithItsUnitPriceAndPortionCount() {
        val store = line("青树面馆（城北店）", 20, 20)
        val item = line("番茄牛肉面", 110, 90, 160)
        val served = line("x1份", 362, 121)
        val dining = StoreOrderEvidence.Order(1980, store, true)
        val rows = listOf(store, item, line("￥22", 360, 92), served, line("优惠券", 18, 170),
            line("-￥2.2", 360, 170), line("共1份 总价￥19.8", 300, 222))
        assertEquals("番茄牛肉面", ReceiptProductEvidence.read(rows, null, dining))
        assertNull(ReceiptProductEvidence.read(rows - served, null, dining))
        assertNull(ReceiptProductEvidence.read(rows + line("x2份", 362, 155), null, dining))
    }
}
