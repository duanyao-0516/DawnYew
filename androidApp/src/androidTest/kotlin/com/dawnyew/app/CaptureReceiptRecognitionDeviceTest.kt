package com.dawnyew.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dawnyew.app.capture.CaptureRecognizer
import com.dawnyew.core.Direction
import com.dawnyew.platform.ocr.AndroidOfflineOcrEngine
import com.dawnyew.presentation.CaptureDraftUi
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
class CaptureReceiptRecognitionDeviceTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun receipt(includeAmountDetail: Boolean): Bitmap {
        val image = Bitmap.createBitmap(940, 920, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        canvas.drawColor(Color.WHITE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        }
        fun line(text: String, y: Float, size: Float) {
            paint.textSize = size
            canvas.drawText(text, (image.width - paint.measureText(text)) / 2f, y, paint)
        }
        line("支付成功", 160f, 60f)
        line("-12.34", 330f, 78f)
        if (includeAmountDetail) line("实付款：￥12.34", 505f, 54f)
        line("支付时间 2026-10-18 12:30:20", 680f, 44f)
        return image
    }

    private suspend fun recognition(includeAmountDetail: Boolean): CaptureDraftUi {
        val result = CaptureRecognizer.fromBitmap(context, receipt(includeAmountDetail))
        return assertNotNull(result.draft, result.explanation)
    }

    @Test fun legibleReceiptWithLowerScoresStillRequiresConfirmation() = runBlocking {
        val draft = recognition(includeAmountDetail = true)
        assertFalse(draft.autoBookEligible)
        assertEquals("12.34", draft.amount)
        assertEquals(Direction.EXPENSE, draft.direction)
        assertEquals("2026-10-18T12:30:20", draft.occurrence)
        assertTrue(draft.fingerprint?.matches(Regex("[0-9a-f]{64}")) == true)
    }

    @Test fun corroboratedReceiptQualifiesUsingActualOfflineModel() = runBlocking {
        val bitmap = corroboratedReceiptBitmap()
        val encoded = ByteArrayOutputStream()
        assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, encoded))
        val legacyFingerprint = MessageDigest.getInstance("SHA-256").digest(encoded.toByteArray()).toHexString()
        val engine = AndroidOfflineOcrEngine.getInstance(context)
        engine.release()
        launch(start = CoroutineStart.UNDISPATCHED) { engine.prepare() }
        val result = CaptureRecognizer.fromBitmap(context, bitmap)
        val draft = assertNotNull(result.draft, result.explanation)
        assertTrue(bitmap.isRecycled)
        assertEquals(legacyFingerprint, draft.fingerprint, "Receipts saved before concurrent fingerprinting must still match.")
        assertTrue(draft.autoBookEligible, "The signed headline and explicit renminbi amount must independently agree.")
        assertEquals("12.34", draft.amount)
        assertEquals(Direction.EXPENSE, draft.direction)
        assertEquals("2026-10-18T12:30:20", draft.occurrence)
    }

    @Test fun clearSingleAmountRemainsReviewOnlyUsingActualOfflineModel() = runBlocking {
        val draft = recognition(includeAmountDetail = false)
        assertEquals("12.34", draft.amount)
        assertEquals(Direction.EXPENSE, draft.direction)
        assertFalse(draft.autoBookEligible)
    }
}

/** Fixed synthetic payment receipt shared by the native OCR and floating booking device tests. */
internal fun corroboratedReceiptBitmap(): Bitmap {
    val image = Bitmap.createBitmap(940, 920, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(image)
    canvas.drawColor(Color.WHITE)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }
    fun centered(text: String, y: Float, size: Float) {
        paint.textSize = size
        canvas.drawText(text, (image.width - paint.measureText(text)) / 2f, y, paint)
    }
    fun detail(label: String, value: String, y: Float, size: Float) {
        paint.textSize = size
        canvas.drawText(label, 54f, y, paint)
        canvas.drawText(value, image.width - 54f - paint.measureText(value), y, paint)
    }
    centered("支付成功", 160f, 60f)
    centered("-12.34", 330f, 78f)
    detail("实付金额", "人民币12.34元", 505f, 48f)
    detail("交易时间", "2026-10-18 12:30:20", 680f, 36f)
    return image
}
