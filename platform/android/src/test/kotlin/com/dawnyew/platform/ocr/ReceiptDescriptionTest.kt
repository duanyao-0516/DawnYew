package com.dawnyew.platform.ocr

import com.dawnyew.core.CaptureCategoryHint
import com.dawnyew.core.OcrPoint
import com.dawnyew.core.OcrTextBlock
import org.junit.Assert.*
import org.junit.Test

class ReceiptDescriptionTest {
    private fun block(text: String, left: Int, y: Int, width: Int = 80) =
        OcrTextBlock(text, .98f, listOf(OcrPoint(left.toFloat(), y.toFloat()), OcrPoint((left + width).toFloat(), y.toFloat()),
            OcrPoint((left + width).toFloat(), y + 15f), OcrPoint(left.toFloat(), y + 15f)))

    @Test fun paymentNoteUsesOnlyThePayeePairedWithTheActualAmount() {
        val lines = listOf(block("支付成功", 100, 20), block("￥12.50", 115, 45),
            block("星河食品有限公司", 20, 75), block("￥12.50", 230, 75), block("付款方式", 20, 100),
            block("广告咖啡店", 20, 145), block("￥12.50", 230, 145))
        assertEquals("星河食品有限公司", ReceiptDescriptions.paymentMerchant(lines.shuffled(), 1250))
        assertNull(ReceiptDescriptions.paymentMerchant(lines, 1000))
        assertNull(ReceiptDescriptions.paymentMerchant(lines.map { if (it.text == "星河食品有限公司") it.copy(text = "实付金额") else it }, 1250))
        assertNull(ReceiptDescriptions.paymentMerchant(lines + block("另一收款方", 103, 75), 1250))
    }

    @Test fun deliverySummarizesPurchasesAndSkipsFeesCouponsAndAddress() {
        val total = block("合计", 10, 195)
        val rows = listOf(block("配送地址：星河路 5 号", 10, 5), block("商品费用", 10, 40),
            block("小树咖啡（城北店）", 10, 70), block("香芋拿铁", 40, 100), block("￥20", 220, 100),
            block("打包费", 10, 130), block("￥1", 220, 130),
            block("活动优惠", 10, 160), block("-￥3", 220, 160), total,
            block("广告", 10, 210), block("耳机", 20, 240), block("实付￥99", 220, 240))
        val details = ReceiptDescriptions.delivery(rows, listOf(total))
        assertEquals("小树咖啡（城北店）", details.merchant)
        assertEquals("香芋拿铁", details.product)
    }

    @Test fun deliveryFooterAllowsALogoAndItsAdjacentServiceDescriptionInSeparateBoxes() {
        val total = block("合计", 10, 195)
        val name = block("星河超市", 10, 245, 90)
        val service = block("30分钟快送超市", 98, 246)
        assertEquals("星河超市", ReceiptDescriptions.delivery(listOf(total, name, service), listOf(total)).merchant)
        assertNull(ReceiptDescriptions.delivery(listOf(total, name, service.copy(text = "领取优惠券")), listOf(total)).merchant)
    }

    @Test fun tripUsesStopRowsInsideTheReceiptOnly() {
        val lines = listOf(block("01:23", 10, 10), block("地图地名", 110, 10),
            block("行程结束|全程2.5公里，5分钟", 10, 50), block("12:01", 10, 80), block("车站", 110, 80),
            block("12:06", 10, 110), block("咖啡馆", 110, 110), block("呼叫返程", 250, 110),
            block("费用说明", 190, 150))
        assertEquals("车站 → 咖啡馆 · 全程2.5公里，5分钟", ReceiptDescriptions.trip(lines).product)
    }

    @Test fun snacksUsePurchasedFoodAndDistinguishEquipmentAndMixedOrders() {
        assertTrue(ReceiptCategoryEvidence.isSnackPurchase(null, listOf("冰拿铁")))
        assertTrue(ReceiptCategoryEvidence.isSnackPurchase(null, listOf("冰美式", "无糖可乐", "鲜榨橙汁")))
        for (label in listOf("饮品", "鲜果", "水果")) {
            assertEquals(CaptureCategoryHint.SNACKS,
                ReceiptCategoryEvidence.suggest(listOf(block("账单分类：$label", 10, 50))))
        }
        assertTrue(ReceiptCategoryEvidence.isSnackPurchase(null, listOf("云南蓝莓", "红心猕猴桃")))
        assertFalse(ReceiptCategoryEvidence.isSnackPurchase(null, listOf("云南蓝莓", "洗衣液")))
        assertFalse(ReceiptCategoryEvidence.isSnackPurchase("鲜果咖啡店", listOf("商用咖啡机")))
        for (title in listOf("苹果手机", "Apple 苹果 iPhone 16 Pro", "苹果 AirPods Pro 2", "咖啡色毛衣", "葡萄牙进口雨伞", "草莓味牙膏"))
            assertFalse(title, ReceiptCategoryEvidence.isSnackPurchase(null, listOf(title)))
        assertFalse(ReceiptCategoryEvidence.isSnackPurchase("咖啡馆", listOf("招牌牛肉面")))
    }
}
