package com.storagesense.app.indexing

import javax.inject.Inject
import javax.inject.Singleton

data class TextChunk(
    val index: Int,
    val text: String,
    val pageNumber: Int? = null
)

@Singleton
class TextChunker @Inject constructor() {

    companion object {
        // Approximate 400 tokens ~ 1600 characters
        const val DEFAULT_CHUNK_SIZE_CHARS = 1600
        // Approximate 80 tokens ~ 320 characters
        const val DEFAULT_OVERLAP_CHARS = 320
    }

    /**
     * Splits text into overlapping chunks using recursive character splitting.
     * Order of split delimiters: \n\n -> \n -> . -> ' '
     */
    fun chunk(
        text: String,
        chunkSize: Int = DEFAULT_CHUNK_SIZE_CHARS,
        overlap: Int = DEFAULT_OVERLAP_CHARS,
        pageNumber: Int? = null
    ): List<TextChunk> {
        if (text.isBlank()) return emptyList()
        val cleaned = text.trim()
        if (cleaned.length <= chunkSize) {
            return listOf(TextChunk(0, cleaned, pageNumber))
        }

        val chunks = mutableListOf<String>()
        var startIndex = 0

        while (startIndex < cleaned.length) {
            var endIndex = (startIndex + chunkSize).coerceAtMost(cleaned.length)

            // If not at the end of the text, look for a natural break point backwards without substring allocation
            if (endIndex < cleaned.length) {
                val breakEnd = findBreakPoint(cleaned, startIndex, endIndex)
                if (breakEnd - startIndex > (chunkSize / 2)) {
                    endIndex = breakEnd
                }
            }

            val chunkText = cleaned.substring(startIndex, endIndex).trim()
            if (chunkText.isNotEmpty()) {
                chunks.add(chunkText)
            }

            if (endIndex >= cleaned.length) break
            // Move forward by chunkSize - overlap
            val step = (endIndex - startIndex - overlap).coerceAtLeast(1)
            startIndex += step
        }

        return chunks.mapIndexed { index, content ->
            TextChunk(index, content, pageNumber)
        }
    }

    private fun findBreakPoint(text: String, start: Int, end: Int): Int {
        val searchFrom = end - 1

        val pBreak = text.lastIndexOf("\n\n", searchFrom)
        if (pBreak >= start) return pBreak + 2

        val nBreak = text.lastIndexOf('\n', searchFrom)
        if (nBreak >= start) return nBreak + 1

        val sBreak = text.lastIndexOf(". ", searchFrom)
        if (sBreak >= start) return sBreak + 2

        val wBreak = text.lastIndexOf(' ', searchFrom)
        if (wBreak >= start) return wBreak + 1

        return end
    }
}
