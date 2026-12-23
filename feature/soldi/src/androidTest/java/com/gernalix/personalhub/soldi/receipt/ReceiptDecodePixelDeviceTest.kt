package com.gernalix.personalhub.soldi.receipt

import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReceiptDecodePixelDeviceTest {
    @Test
    fun largeSyntheticReceiptIsDownsampledBeforeOcr() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.packageName == "com.gernalix.personalhub.soldi.test")
        check(Build.MANUFACTURER.equals("Google", ignoreCase = true) && Build.MODEL == "Pixel 8a")
        check(InstrumentationRegistry.getArguments().getString("physicalQaAuthorized") == "true")

        val file = File.createTempFile("large-receipt-", ".png", context.cacheDir)
        val original = Bitmap.createBitmap(64, 8192, Bitmap.Config.ARGB_8888)
        try {
            assertTrue(file.outputStream().use { original.compress(Bitmap.CompressFormat.PNG, 100, it) })
            val decoded = decodeReceiptBitmap(context, Uri.fromFile(file))
            try {
                assertEquals(32, decoded.width)
                assertEquals(4096, decoded.height)
            } finally {
                decoded.recycle()
            }
        } finally {
            original.recycle()
            file.delete()
        }
    }
}
