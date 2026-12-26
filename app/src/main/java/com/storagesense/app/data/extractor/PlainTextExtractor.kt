package com.storagesense.app.data.extractor

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.charset.StandardCharsets

class PlainTextExtractor : DocumentExtractor {

    private val supported = setOf("txt", "md", "csv", "json", "xml", "log", "kt", "java", "py", "sh")

    override fun canHandle(extension: String): Boolean {
        return supported.contains(extension.lowercase())
    }

    override suspend fun extractText(file: File): ExtractionResult = withContext(Dispatchers.IO) {
        try {
            val maxChars = 512 * 1024
            val sb = StringBuilder()
            file.bufferedReader(StandardCharsets.UTF_8).use { reader ->
                val buf = CharArray(8192)
                var remaining = maxChars
                while (remaining > 0) {
                    val read = reader.read(buf, 0, minOf(buf.size, remaining))
                    if (read == -1) break
                    sb.append(buf, 0, read)
                    remaining -= read
                }
            }
            val text = sb.toString().trim()
            ExtractionResult(
                fullText = text,
                pages = listOf(ExtractedPage(1, text)),
                needsOcrFallback = false
            )
        } catch (_: Exception) {
            ExtractionResult(fullText = "")
        }
    }
}
