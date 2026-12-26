package com.storagesense.app.data.extractor

import android.content.Context
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

class PdfExtractor(context: Context) : DocumentExtractor {

    init {
        try {
            PDFBoxResourceLoader.init(context.applicationContext)
        } catch (_: Exception) {
        }
    }

    override fun canHandle(extension: String): Boolean {
        return extension.equals("pdf", ignoreCase = true)
    }

    override suspend fun extractText(file: File): ExtractionResult = withContext(Dispatchers.IO) {
        try {
            val memSetting = if (file.length() > 8L * 1024L * 1024L) {
                MemoryUsageSetting.setupTempFileOnly()
            } else {
                MemoryUsageSetting.setupMainMemoryOnly()
            }
            PDDocument.load(file, memSetting).use { document ->
                val numPages = document.numberOfPages
                if (numPages <= 0) {
                    return@withContext ExtractionResult(fullText = "", needsOcrFallback = true)
                }

                val maxPages = minOf(numPages, 35)
                val stripper = PDFTextStripper().apply {
                    startPage = 1
                    endPage = maxPages
                }
                val fullText = stripper.getText(document).trim()
                val avgCharsPerPage = if (maxPages > 0) fullText.length / maxPages else 0
                val needsOcr = maxPages > 0 && avgCharsPerPage < 30

                ExtractionResult(
                    fullText = fullText,
                    pages = emptyList(),
                    needsOcrFallback = needsOcr
                )
            }
        } catch (_: Exception) {
            ExtractionResult(fullText = "", needsOcrFallback = true)
        }
    }
}
