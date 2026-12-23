package com.gernalix.personalhub

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gernalix.personalhub.soldi.receipt.ReceiptOcrProcessor
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReceiptOcrPackagingTest {
    @Test fun bundledRecognizerReadsSyntheticReceipt() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val image = Bitmap.createBitmap(800, 200, Bitmap.Config.ARGB_8888)
        val receipt = File.createTempFile("ocr-packaging", ".png", context.cacheDir)
        try {
            val canvas = Canvas(image)
            canvas.drawColor(Color.WHITE)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                textSize = 72f
            }
            canvas.drawText("TOTAL 12.34", 40f, 130f, paint)
            receipt.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            val recognized = ReceiptOcrProcessor().recognize(context, Uri.fromFile(receipt))
            assertTrue(recognized.contains("TOTAL", ignoreCase = true))
            assertTrue(recognized.contains("12.34"))
        } finally {
            image.recycle()
            receipt.delete()
        }
    }
}
