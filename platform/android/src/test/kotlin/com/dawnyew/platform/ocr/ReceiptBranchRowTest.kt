package com.dawnyew.platform.ocr

import com.dawnyew.core.OcrPoint
import com.dawnyew.core.OcrTextBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReceiptBranchRowTest {
    private fun row(text: String, x: Float, y: Float) = OcrTextBlock(text, .97f, listOf(
        OcrPoint(x,y), OcrPoint(x+75,y), OcrPoint(x+75,y+20), OcrPoint(x,y+20)))

    @Test fun onlyAddsHanToTheExistingBranch() {
        val old = "QLeaf咖啡(河青桥云巷店)>"
        assertEquals("QLeaf咖啡(星河青桥西云巷店)>",
            ReceiptBranchRow.insertion(old, "Q Leaf 咖啡（星河青桥西云巷店）"))
        for (read in listOf(null, old, "QLeaf咖啡(星河青桥云2巷店)", "QLeaf咖啡(星河青桥西兰巷店)",
            "QLeaf茶饮(星河青桥西云巷店)", "QLeaf咖啡(星河青桥西云巷店) ¥31")) {
            assertNull(ReceiptBranchRow.insertion(old, read))
        }
    }

    @Test fun merchantRequiresAnUnambiguousNearbyField() {
        val payee = row("收款方", 0f, 10f)
        val name = row("某咖啡（花园店）", 100f, 10f)
        val other = row("另一咖啡（东门店）", 190f, 10f)
        assertEquals(name, ReceiptBranchRow.target(listOf(payee, name)))
        assertNull(ReceiptBranchRow.target(listOf(payee, name, other)))
        val header = row("商品费用", 98f, 0f)
        val shop = row(name.text, 100f, 55f)
        assertEquals(shop, ReceiptBranchRow.target(listOf(header, shop)))
        assertNull(ReceiptBranchRow.target(listOf(header, row(name.text, 100f, 180f))))
        assertNull(ReceiptBranchRow.target(listOf(row("促销专区", 98f, 0f), shop)))
    }
}
