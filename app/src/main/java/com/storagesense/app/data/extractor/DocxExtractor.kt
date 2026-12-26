package com.storagesense.app.data.extractor

import android.util.Xml
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

class DocxExtractor : DocumentExtractor {

    override fun canHandle(extension: String): Boolean {
        return extension.equals("docx", ignoreCase = true)
    }

    override suspend fun extractText(file: File): ExtractionResult = withContext(Dispatchers.IO) {
        try {
            ZipFile(file).use { zip ->
                val docEntry = zip.getEntry("word/document.xml")
                    ?: return@withContext ExtractionResult(fullText = "")
                val text = BufferedInputStream(zip.getInputStream(docEntry), 16_384).use { stream ->
                    parseDocumentXml(stream)
                }
                ExtractionResult(
                    fullText = text,
                    pages = listOf(ExtractedPage(1, text)),
                    needsOcrFallback = false
                )
            }
        } catch (_: Exception) {
            ExtractionResult(fullText = "")
        }
    }

    fun extractFromStream(inputStream: InputStream): ExtractionResult {
        var text = ""
        ZipInputStream(BufferedInputStream(inputStream, 16_384)).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (entry.name == "word/document.xml") {
                    text = parseDocumentXml(zip)
                    break
                }
                entry = zip.nextEntry
            }
        }
        return ExtractionResult(
            fullText = text,
            pages = listOf(ExtractedPage(1, text)),
            needsOcrFallback = false
        )
    }

    private fun parseDocumentXml(stream: InputStream): String {
        val sb = StringBuilder()
        val parser = Xml.newPullParser().apply {
            try {
                setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            } catch (_: Exception) {}
        }
        parser.setInput(stream, "UTF-8")
        var inTextTag = false
        var eventType = parser.eventType

        while (eventType != XmlPullParser.END_DOCUMENT) {
            when (eventType) {
                XmlPullParser.START_TAG -> {
                    val name = parser.name
                    if (name == "t" || name.endsWith(":t")) {
                        inTextTag = true
                    } else if (name == "p" || name.endsWith(":p")) {
                        if (sb.isNotEmpty()) sb.append('\n')
                    }
                }
                XmlPullParser.TEXT -> {
                    if (inTextTag) {
                        val txt = parser.text
                        if (!txt.isNullOrEmpty()) sb.append(txt)
                    }
                }
                XmlPullParser.END_TAG -> {
                    val name = parser.name
                    if (name == "t" || name.endsWith(":t")) {
                        inTextTag = false
                        sb.append(' ')
                    }
                }
            }
            eventType = parser.next()
        }
        return sb.toString().trim()
    }
}
