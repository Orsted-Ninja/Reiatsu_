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

class PptxExtractor : DocumentExtractor {

    companion object {
        private val SLIDE_NUM_REGEX = Regex("ppt/slides/slide(\\d+)\\.xml")
        private const val MAX_EXTRACTED_CHARS = 180_000
    }

    override fun canHandle(extension: String): Boolean {
        return extension.equals("pptx", ignoreCase = true)
    }

    override suspend fun extractText(file: File): ExtractionResult = withContext(Dispatchers.IO) {
        try {
            // ZipFile uses O(1) central directory lookup, skipping large embedded ppt/media/* entries
            ZipFile(file).use { zip ->
                val slideEntries = mutableListOf<Pair<Int, java.util.zip.ZipEntry>>()
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    val match = SLIDE_NUM_REGEX.matchEntire(entry.name)
                    if (match != null) {
                        val slideNum = match.groupValues[1].toIntOrNull() ?: 0
                        slideEntries.add(slideNum to entry)
                    }
                }
                slideEntries.sortBy { it.first }

                val parser = Xml.newPullParser().apply {
                    try {
                        setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                    } catch (_: Exception) {}
                }
                val slidePages = ArrayList<ExtractedPage>(slideEntries.size)
                var totalChars = 0

                for ((slideNum, entry) in slideEntries) {
                    if (totalChars >= MAX_EXTRACTED_CHARS) break
                    BufferedInputStream(zip.getInputStream(entry), 16_384).use { stream ->
                        val text = parseSlideXml(parser, stream)
                        if (text.isNotEmpty()) {
                            slidePages.add(ExtractedPage(slideNum, text))
                            totalChars += text.length
                        }
                    }
                }

                val fullText = slidePages.joinToString("\n\n") { it.text }
                ExtractionResult(
                    fullText = fullText,
                    pages = slidePages,
                    needsOcrFallback = false
                )
            }
        } catch (_: Exception) {
            ExtractionResult(fullText = "")
        }
    }

    fun extractFromStream(inputStream: InputStream): ExtractionResult {
        val slidePages = mutableListOf<ExtractedPage>()
        val parser = Xml.newPullParser().apply {
            try {
                setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            } catch (_: Exception) {}
        }

        ZipInputStream(BufferedInputStream(inputStream, 16_384)).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                val match = SLIDE_NUM_REGEX.matchEntire(entry.name)
                if (match != null) {
                    val slideNum = match.groupValues[1].toIntOrNull() ?: 0
                    val text = parseSlideXml(parser, zip)
                    if (text.isNotEmpty()) {
                        slidePages.add(ExtractedPage(slideNum, text))
                    }
                }
                entry = zip.nextEntry
            }
        }

        val sortedSlides = slidePages.sortedBy { it.pageNumber }
        val fullText = sortedSlides.joinToString("\n\n") { it.text }
        return ExtractionResult(
            fullText = fullText,
            pages = sortedSlides,
            needsOcrFallback = false
        )
    }

    private fun parseSlideXml(parser: XmlPullParser, stream: InputStream): String {
        val slideText = StringBuilder()
        parser.setInput(stream, "UTF-8")
        var inTextTag = false
        var eventType = parser.eventType

        while (eventType != XmlPullParser.END_DOCUMENT) {
            when (eventType) {
                XmlPullParser.START_TAG -> {
                    val tagName = parser.name
                    if (tagName == "t" || tagName.endsWith(":t")) {
                        inTextTag = true
                    } else if (tagName == "p" || tagName.endsWith(":p")) {
                        if (slideText.isNotEmpty()) slideText.append('\n')
                    }
                }
                XmlPullParser.TEXT -> {
                    if (inTextTag) {
                        val txt = parser.text
                        if (!txt.isNullOrEmpty()) slideText.append(txt)
                    }
                }
                XmlPullParser.END_TAG -> {
                    val tagName = parser.name
                    if (tagName == "t" || tagName.endsWith(":t")) {
                        inTextTag = false
                        slideText.append(' ')
                    }
                }
            }
            eventType = parser.next()
        }
        return slideText.toString().trim()
    }
}
