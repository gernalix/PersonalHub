package com.gernalix.personalhub.soldi.receipt

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import com.gernalix.personalhub.soldi.FinanceBitmapSampling
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/** On-device receipt OCR restored from the former Soldi implementation. */
class ReceiptOcrProcessor {
    suspend fun recognize(context: Context, uri: Uri): String = withContext(Dispatchers.IO) {
        recognizeAndRecycleBitmap(decodeReceiptBitmap(context, uri)).toReceiptLineText()
    }

    private fun Text.toReceiptLineText(): String {
        val lines = textBlocks
            .flatMap { block -> block.lines }
            .mapNotNull { line ->
                val box = line.boundingBox ?: return@mapNotNull null
                OcrLine(line.text.trim(), box.top, box.left, box.height())
            }
            .filter { it.text.isNotBlank() }
            .sortedWith(compareBy<OcrLine> { it.top }.thenBy { it.left })

        if (lines.isEmpty()) return text

        val rowTolerance = (lines.map { it.height }.filter { it > 0 }.average().takeIf { !it.isNaN() } ?: 24.0) * 0.65
        val rows = mutableListOf<MutableList<OcrLine>>()
        lines.forEach { line ->
            val row = rows.lastOrNull()
            val rowTop = row?.map { it.top }?.average()
            if (row != null && rowTop != null && kotlin.math.abs(line.top - rowTop) <= rowTolerance) {
                row += line
            } else {
                rows += mutableListOf(line)
            }
        }

        return rows
            .flatMap { row -> row.sortedBy { it.left }.map { it.text } }
            .joinToString("\n")
    }

    private data class OcrLine(
        val text: String,
        val top: Int,
        val left: Int,
        val height: Int,
    )
}

/** Owns the bitmap until ML Kit completes, even when the waiting coroutine is cancelled. */
internal suspend fun recognizeAndRecycleBitmap(bitmap: Bitmap): Text {
    val recognizer = try {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    } catch (error: Exception) {
        bitmap.recycle()
        throw error
    }
    return suspendCancellableCoroutine { continuation ->
        fun release() {
            bitmap.recycle()
            recognizer.close()
        }
        if (!continuation.isActive) {
            release()
            return@suspendCancellableCoroutine
        }
        try {
            recognizer.process(InputImage.fromBitmap(bitmap, 0)).addOnCompleteListener { task ->
                try {
                    if (continuation.isActive) {
                        when {
                            task.isCanceled -> continuation.cancel()
                            task.isSuccessful -> continuation.resume(task.result)
                            else -> continuation.resumeWithException(
                                task.exception ?: IllegalStateException("OCR failed."),
                            )
                        }
                    }
                } finally {
                    // Coroutine cancellation does not stop ML Kit from reading this bitmap.
                    release()
                }
            }
        } catch (error: Exception) {
            release()
            continuation.resumeWithException(error)
        }
    }
}

internal fun decodeReceiptBitmap(context: Context, uri: Uri): Bitmap {
    val source = if (uri.scheme == "file") {
        ImageDecoder.createSource(File(requireNotNull(uri.path)))
    } else {
        ImageDecoder.createSource(context.contentResolver, uri)
    }
    return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val width = info.size.width
        val height = info.size.height
        val scale = minOf(
            1.0,
            FinanceBitmapSampling.MAX_SIDE.toDouble() / maxOf(width, height),
            sqrt(FinanceBitmapSampling.MAX_PIXELS.toDouble() / (width.toLong() * height)),
        )
        if (scale < 1.0) {
            decoder.setTargetSize((width * scale).toInt().coerceAtLeast(1), (height * scale).toInt().coerceAtLeast(1))
        }
    }
}
