package com.storagesense.app.ai.ocr

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.ExifInterface
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.math.max

data class OcrResult(
    val fullText: String,
    val isScreenshot: Boolean = false,
    val lineCount: Int = 0
)

@Singleton
class OcrEngine @Inject constructor() {

    companion object {
        private val STATUS_BAR_TIME_REGEX = Regex("\\b\\d{1,2}:\\d{2}\\s?(am|pm)\\b", RegexOption.IGNORE_CASE)
    }

    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    suspend fun recognizeText(file: File): OcrResult = withContext(Dispatchers.IO) {
        if (!file.exists() || !file.canRead()) return@withContext OcrResult("")
        if (file.extension.equals("pdf", ignoreCase = true)) {
            return@withContext recognizePdf(file)
        }
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, boundsOpts)
        val maxDim = max(boundsOpts.outWidth, boundsOpts.outHeight)
        if (maxDim <= 0) return@withContext OcrResult("")

        var sample = 1
        while (maxDim / sample > 1600) sample *= 2
        val bitmap = BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply { inSampleSize = sample }
        ) ?: return@withContext OcrResult("")

        val rotation = try {
            when (ExifInterface(file.absolutePath).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90
                ExifInterface.ORIENTATION_ROTATE_180 -> 180
                ExifInterface.ORIENTATION_ROTATE_270 -> 270
                else -> 0
            }
        } catch (_: Exception) {
            0
        }
        try {
            recognizeBitmap(bitmap, rotation)
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    suspend fun recognizePdf(file: File, maxPages: Int = 3): OcrResult = withContext(Dispatchers.IO) {
        if (!file.exists() || !file.canRead()) return@withContext OcrResult("")
        try {
            android.os.ParcelFileDescriptor.open(file, android.os.ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                android.graphics.pdf.PdfRenderer(pfd).use { renderer ->
                    val fullTextBuilder = StringBuilder()
                    var totalLines = 0
                    var isScreenshot = false

                    val pagesToProcess = minOf(renderer.pageCount, maxPages)
                    for (pageIdx in 0 until pagesToProcess) {
                        val page = renderer.openPage(pageIdx)
                        var bitmap: Bitmap? = null
                        try {
                            val rawMax = max(page.width, page.height).coerceAtLeast(1)
                            val scale = minOf(2f, 1600f / rawMax)
                            val width = (page.width * scale).toInt().coerceAtLeast(1)
                            val height = (page.height * scale).toInt().coerceAtLeast(1)
                            bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                            bitmap.eraseColor(Color.WHITE)
                            page.render(bitmap, null, null, android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        } finally {
                            page.close()
                        }

                        try {
                            val pageResult = recognizeBitmap(bitmap!!, 0)
                            if (pageResult.fullText.isNotBlank()) {
                                fullTextBuilder.append(pageResult.fullText).append("\n\n")
                                totalLines += pageResult.lineCount
                                if (pageResult.isScreenshot) isScreenshot = true
                            }
                        } finally {
                            bitmap?.let { if (!it.isRecycled) it.recycle() }
                        }
                    }

                    OcrResult(
                        fullText = fullTextBuilder.toString().trim(),
                        isScreenshot = isScreenshot,
                        lineCount = totalLines
                    )
                }
            }
        } catch (_: Throwable) {
            OcrResult("")
        }
    }

    suspend fun recognizeBitmap(bitmap: Bitmap, rotationDegrees: Int = 0): OcrResult = suspendCancellableCoroutine { continuation ->
        try {
            val image = InputImage.fromBitmap(bitmap, rotationDegrees)
            val task = recognizer.process(image)
            task.addOnSuccessListener { visionText ->
                if (!continuation.isActive) return@addOnSuccessListener
                val text = visionText.text.trim()
                var lineCount = 0
                for (block in visionText.textBlocks) {
                    lineCount += block.lines.size
                }

                val lower = text.lowercase()
                val isScreenshot = STATUS_BAR_TIME_REGEX.containsMatchIn(lower) ||
                    lower.contains("http://") || lower.contains("https://") ||
                    (lower.contains("wifi") && lower.contains("battery"))

                continuation.resume(
                    OcrResult(
                        fullText = text,
                        isScreenshot = isScreenshot,
                        lineCount = lineCount
                    )
                )
            }
            .addOnFailureListener {
                if (continuation.isActive) continuation.resume(OcrResult(""))
            }
            .addOnCanceledListener {
                if (continuation.isActive) continuation.resume(OcrResult(""))
            }
        } catch (_: Exception) {
            if (continuation.isActive) continuation.resume(OcrResult(""))
        }
    }
}
