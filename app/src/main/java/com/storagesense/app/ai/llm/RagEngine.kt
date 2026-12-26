package com.storagesense.app.ai.llm

import com.storagesense.app.ai.embedding.TextEmbeddingModel
import com.storagesense.app.ai.ocr.OcrEngine
import com.storagesense.app.data.extractor.ExtractorFactory
import com.storagesense.app.data.local.room.DocumentChunkDao
import com.storagesense.app.domain.model.FileCategory
import com.storagesense.app.domain.model.FileItem
import com.storagesense.app.domain.model.SearchResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.sqrt

/**
 * Pure-Kotlin extractive summarizer using Maximal Marginal Relevance (MMR) over sentence
 * embeddings (all-MiniLM-L6-v2 INT8 in production, or test vectors on JVM).
 */
object ExtractiveSummarizer {
    fun splitCleanSentences(content: String): List<String> {
        return content.split(Regex("(?<=[.!?\\n])\\s+"))
            .map { it.replace(Regex("\\s+"), " ").trim() }
            .filter { line ->
                line.length in 28..360 &&
                    !line.startsWith("http", ignoreCase = true) &&
                    !line.startsWith("doi:", ignoreCase = true) &&
                    !line.contains("All rights reserved", ignoreCase = true) &&
                    !line.matches(Regex("^Page\\s+\\d+.*$", RegexOption.IGNORE_CASE))
            }
            .distinct()
    }

    /**
     * Evenly samples up to [maxCount] sentences across top, middle, and bottom so long docs
     * stay represented while keeping inference well under ~250ms.
     */
    fun sampleRepresentativeSentences(sentences: List<String>, maxCount: Int = 28): List<String> {
        if (sentences.size <= maxCount) return sentences
        val result = mutableListOf<String>()
        val step = (sentences.size - 1).toDouble() / (maxCount - 1).toDouble()
        for (i in 0 until maxCount) {
            val idx = kotlin.math.round(i * step).toInt().coerceIn(0, sentences.lastIndex)
            val s = sentences[idx]
            if (result.lastOrNull() != s) result.add(s)
        }
        return result.distinct()
    }

    fun selectKeySentencesMmr(
        sentences: List<String>,
        embeddings: List<FloatArray>,
        maxSentences: Int = 5,
        lambda: Float = 0.55f
    ): List<Int> {
        if (sentences.isEmpty() || embeddings.size != sentences.size) return emptyList()
        val dim = embeddings.firstOrNull()?.size ?: return emptyList()
        if (dim == 0) return emptyList()

        val centroid = FloatArray(dim)
        val normalized = embeddings.map { vec ->
            var vn = 0f
            for (v in vec) vn += v * v
            val denom = sqrt(vn)
            if (denom > 1e-6f) FloatArray(vec.size) { vec[it] / denom } else vec
        }
        for (vec in normalized) {
            if (vec.size == dim) {
                for (i in 0 until dim) centroid[i] += vec[i]
            }
        }
        var norm = 0f
        for (v in centroid) norm += v * v
        norm = sqrt(norm)
        if (norm > 1e-6f) {
            for (i in 0 until dim) centroid[i] /= norm
        }

        val centroidSims = embeddings.map { cosine(it, centroid) }
        val selected = mutableListOf<Int>()
        val remaining = sentences.indices.toMutableList()

        while (selected.size < maxSentences && remaining.isNotEmpty()) {
            var bestIdx = -1
            var bestScore = Float.NEGATIVE_INFINITY
            for (idx in remaining) {
                val relevance = centroidSims[idx] + if (idx < 3 && selected.isEmpty()) 0.08f else 0f
                val redundancy = if (selected.isEmpty()) {
                    0f
                } else {
                    selected.maxOf { sel -> cosine(embeddings[idx], embeddings[sel]) }
                }
                val mmr = lambda * relevance - (1f - lambda) * redundancy
                if (mmr > bestScore) {
                    bestScore = mmr
                    bestIdx = idx
                }
            }
            if (bestIdx == -1) break
            selected.add(bestIdx)
            remaining.remove(bestIdx)
        }
        return selected
    }

    fun cosine(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size || a.isEmpty()) return 0f
        var dot = 0f
        var na = 0f
        var nb = 0f
        for (i in a.indices) {
            dot += a[i] * b[i]
            na += a[i] * a[i]
            nb += b[i] * b[i]
        }
        val denom = sqrt(na) * sqrt(nb)
        return if (denom > 1e-6f) dot / denom else 0f
    }
}

@Singleton
class RagEngine @Inject constructor(
    private val onDeviceLlmEngine: OnDeviceLlmEngine,
    private val textEmbeddingModel: TextEmbeddingModel,
    private val chunkDao: DocumentChunkDao,
    private val extractorFactory: ExtractorFactory,
    private val ocrEngine: OcrEngine
) {
    private fun shouldUseGenerativeLlm(): Boolean {
        return onDeviceLlmEngine.isGemmaEnabledByUser() && onDeviceLlmEngine.isModelAvailable()
    }

    private val stopWords = setOf("the", "for", "and", "with", "from", "that", "this", "what", "find", "show", "notes", "about")

    /**
     * Extracts text content on-demand from chunk database, native document extractors,
     * or ML Kit OCR text recognition for scanned PDFs / photos.
     */
    private suspend fun extractContentForFile(file: FileItem, query: String): String {
        var content = ""
        if (file.id != 0L) {
            try {
                val chunks = chunkDao.getChunksForFile(file.id)
                if (chunks.isNotEmpty()) {
                    val tokens = query.lowercase().split(Regex("\\s+")).filter { it.length > 2 && it !in stopWords }
                    val matchingChunks = if (tokens.isNotEmpty()) {
                        chunks.filter { c -> tokens.any { q -> c.text.contains(q, ignoreCase = true) } }.take(6)
                    } else emptyList()
                    content = if (matchingChunks.isNotEmpty()) {
                        matchingChunks.joinToString("\n\n") { it.text }
                    } else {
                        chunks.take(5).joinToString("\n\n") { it.text }
                    }
                }
            } catch (_: Exception) {}
        }

        if (content.isBlank() || content.length < 50) {
            try {
                val diskFile = File(file.path)
                if (diskFile.exists() && diskFile.canRead()) {
                    val ext = extractorFactory.getExtractor(file.extension)
                    val text = ext?.extractText(diskFile)?.fullText ?: ""
                    content = if (text.length > 50) {
                        text
                    } else if (file.category == FileCategory.DOCUMENT_PDF) {
                        ocrEngine.recognizePdf(diskFile, maxPages = 2).fullText
                    } else if (file.category == FileCategory.IMAGE_PHOTO || file.category == FileCategory.IMAGE_SCREENSHOT) {
                        ocrEngine.recognizeText(diskFile).fullText
                    } else {
                        text
                    }
                }
            } catch (_: Exception) {}
        }
        return content
    }

    /**
     * Generates a streaming RAG answer from top retrieved document chunks.
     * When Gemma weights are present on-device, executes pure on-device LLM reasoning.
     * When weights are absent, provides semantic on-device extraction.
     */
    fun streamAnswer(
        query: String,
        results: List<SearchResult>
    ): Flow<String> = flow {
        if (results.isEmpty()) {
            emit("I searched your storage for **\"$query\"**, but didn't find any matching documents or files. Try indexing additional folders in Settings.")
            return@flow
        }

        val topResults = results.take(3)
        val topResult = topResults.first()
        val primaryContent = extractContentForFile(topResult.file, query)

        // 0. Identity Card & Sensitive Number Fast-Path (Aadhaar / PAN)
        val isAadharQuery = query.contains("aadhar", ignoreCase = true) || query.contains("aadhaar", ignoreCase = true)
        val isPanQuery = Regex("\\bpan\\b", RegexOption.IGNORE_CASE).containsMatchIn(query)

        if (isAadharQuery || isPanQuery) {
            val spacedAadharRegex = Regex("\\b\\d{4}[\\s-]\\d{4}[\\s-]\\d{4}\\b")
            val bareAadharRegex = Regex("\\b\\d{12}\\b")
            val aadharContextRegex = Regex("\\b(aadhaar|aadhar|uidai|unique\\s+identification|government\\s+of\\s+india)\\b", RegexOption.IGNORE_CASE)
            val panRegex = Regex("\\b[A-Z]{5}[0-9]{4}[A-Z]\\b")

            val prioritizedCandidates = results.take(5).sortedByDescending { res ->
                val n = res.file.name.lowercase()
                var weight = 0
                if (isAadharQuery && (n.contains("aadhar") || n.contains("aadhaar"))) weight += 100
                if (isPanQuery && Regex("\\bpan\\b").containsMatchIn(n)) weight += 100
                if (n.contains("report") || n.contains("project") || n.contains("ticket") || n.contains("seminar")) weight -= 80
                weight
            }

            for (candidate in prioritizedCandidates) {
                val n = candidate.file.name.lowercase()
                val isNamedIdentityFile = (isAadharQuery && (n.contains("aadhar") || n.contains("aadhaar"))) ||
                    (isPanQuery && Regex("\\bpan\\b").containsMatchIn(n))
                val candidateContent = extractContentForFile(candidate.file, query)
                if (candidateContent.isBlank()) continue

                if (isAadharQuery) {
                    val spacedMatch = spacedAadharRegex.find(candidateContent)
                    val aadharMatch = spacedMatch ?: if (isNamedIdentityFile || aadharContextRegex.containsMatchIn(candidateContent)) {
                        bareAadharRegex.find(candidateContent)
                    } else null
                    if (aadharMatch != null && (isNamedIdentityFile || (!n.contains("report") && !n.contains("ticket")))) {
                        val formattedNum = if (aadharMatch.value.length == 12 && !aadharMatch.value.contains(" ")) {
                            "${aadharMatch.value.substring(0, 4)} ${aadharMatch.value.substring(4, 8)} ${aadharMatch.value.substring(8, 12)}"
                        } else {
                            aadharMatch.value
                        }
                        emit("Found your Aadhaar details in **${candidate.file.name}**:\n\n💳 **Aadhaar Number**: `${formattedNum}`\n📂 **File Path**: `${candidate.file.path}`\n\n*(Extracted 100% locally on-device)*\n\n")
                        return@flow
                    }
                }

                if (isPanQuery) {
                    val panMatch = panRegex.find(candidateContent)
                    if (panMatch != null && (isNamedIdentityFile || (!n.contains("report") && !n.contains("ticket")))) {
                        emit("Found your PAN card details in **${candidate.file.name}**:\n\n🪪 **PAN Number**: `${panMatch.value}`\n📂 **File Path**: `${candidate.file.path}`\n\n*(Extracted 100% locally on-device)*\n\n")
                        return@flow
                    }
                }
            }

            val idFile = prioritizedCandidates.firstOrNull {
                val n = it.file.name.lowercase()
                (isAadharQuery && (n.contains("aadhar") || n.contains("aadhaar"))) || (isPanQuery && Regex("\\bpan\\b").containsMatchIn(n))
            }
            if (idFile != null) {
                emit("Found your identity document **${idFile.file.name}**:\n\n📂 **File Path**: `${idFile.file.path}`\n\n*(Note: If this PDF is password-protected by UIDAI, open it directly using the card below to enter your password)*\n\n")
                return@flow
            }
        }

        // 1. Explicit Document / Notes Summarization (LLM as Dedicated Summarizer)
        val isExplicitSummaryRequest = query.contains("summar", ignoreCase = true) ||
                query.contains("explain", ignoreCase = true) ||
                query.contains("what is in", ignoreCase = true) ||
                query.contains("overview of", ignoreCase = true)


        if (isExplicitSummaryRequest && primaryContent.isNotBlank()) {
            val digest = buildRepresentativeDigest(primaryContent)

            if (shouldUseGenerativeLlm()) {
                val modelName = onDeviceLlmEngine.getDetectedModelName() ?: "LLM"
                val userContent = """
                    You are Reiatsu, an intelligent on-device document assistant running locally on Android.
                    Summarize the following representative content from "${topResult.file.name}" to address the request: "$query".
                    Structure your summary clearly:
                    1. Overview & Core Objective
                    2. Key Concepts & Findings
                    3. Main Takeaways
                    Keep the response concise and under 200 words.

                    Content Digest:
                    $digest

                    Summary:
                """.trimIndent()
                val prompt = formatTurnPrompt(modelName, userContent)

                var emittedAny = false
                try {
                    onDeviceLlmEngine.streamGenerate(prompt).collect { token ->
                        emittedAny = true
                        emit(token)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {}

                if (emittedAny) {
                    val modelName = onDeviceLlmEngine.getDetectedModelName() ?: "LLM"
                    emit("\n\n*(Summarized by on-device $modelName from indexed file)*")
                    return@flow
                }
            }

            // Structured generator fallback when LLM is not loaded
            val summaryText = generateStructuredSummary(topResult.file, primaryContent)
            emit(summaryText)
            return@flow
        }

        // 2. Standard Search Results (Finding files is 100% deterministic & indexed via Okapi BM25)
        val intro = "Found **${results.size}** matching files for **\"$query\"**:\n\n"
        emit(intro)

        for ((idx, res) in topResults.withIndex()) {
            val fileName = res.file.name
            val rawSnippet = if (idx == 0 && primaryContent.isNotBlank()) {
                primaryContent.take(160)
            } else {
                res.matchedSnippet ?: "Relevant content match"
            }
            val cleanSnippet = rawSnippet.replace("<b>", "").replace("</b>", "").replace(Regex("\\s+"), " ").trim()
            val scorePct = res.similarityPercent
            val bullet = "${idx + 1}. **$fileName** ($scorePct% match)\n   > *\"${cleanSnippet.take(160)}\"*\n\n"
            emit(bullet)
        }

        val footer = if (shouldUseGenerativeLlm()) {
            "*(Found via indexed chunk search • Gemma LLM enabled for summaries)*"
        } else {
            "*(Lite Mode: SQLite FTS4 + MiniLM INT8 • Enable Gemma LLM in Settings for generative prose)*"
        }
        emit("\n$footer")
    }.flowOn(Dispatchers.IO)

    /**
     * Generates a concise on-device AI summary of a specific document's contents.
     * Takes introductory sections ("a few of the top") plus key body and conclusion excerpts.
     */
    fun streamDocumentSummary(
        file: FileItem,
        query: String,
        content: String
    ): Flow<String> = flow {
        if (content.isBlank()) {
            emit("Found **${file.name}**, but no readable text could be extracted to summarize.")
            return@flow
        }

        val digest = buildRepresentativeDigest(content)

        if (shouldUseGenerativeLlm()) {
            val modelName = onDeviceLlmEngine.getDetectedModelName() ?: "LLM"
            val userContent = """
                You are Reiatsu, an intelligent on-device document assistant running locally on Android.
                Provide a structured, comprehensive summary of this document ("${file.name}").
                Structure your response into:
                1. Overview & Core Objective
                2. Key Concepts, Findings & Details
                3. Main Takeaways
                Keep it concise and under 200 words.

                Document Digest:
                $digest

                Summary:
            """.trimIndent()
            val prompt = formatTurnPrompt(modelName, userContent)

            var emittedAny = false
            try {
                onDeviceLlmEngine.streamGenerate(prompt).collect { token ->
                    emittedAny = true
                    emit(token)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Fallback to neural extractive summary
            }

            if (emittedAny) {
                emit("\n\n*(Summarized by on-device $modelName)*")
                return@flow
            }
        }

        // Lite Architecture: MiniLM-L6-v2 Neural Extractive MMR summary
        val summaryText = generateStructuredSummary(file, content)
        emit(summaryText)
    }.flowOn(Dispatchers.IO)

    private fun formatTurnPrompt(modelName: String, userContent: String): String {
        val isGemma4 = modelName.contains("gemma-4", ignoreCase = true) ||
                modelName.contains("gemma4", ignoreCase = true) ||
                modelName.endsWith(".litertlm", ignoreCase = true)
        return if (isGemma4) {
            "<|turn>user\n$userContent<turn|>\n<|turn>model\n"
        } else {
            "<start_of_turn>user\n$userContent<end_of_turn>\n<start_of_turn>model\n"
        }
    }

    /**
     * Intelligently samples from the document:
     * - Top introductory section (~1400 chars) for title, abstract, and core objective
     * - Core middle section (~1200 chars) for body findings and methods
     * - Concluding section (~1000 chars) for final takeaways and results
     */
    private fun buildRepresentativeDigest(rawText: String): String {
        val trimmed = rawText.trim()
        if (trimmed.length <= 3600) return trimmed

        val topPortion = trimmed.take(1400).trimEnd()
        val remaining = trimmed.drop(1400)

        val middleStart = (remaining.length / 2 - 600).coerceAtLeast(0)
        val middleEnd = (middleStart + 1200).coerceAtMost(remaining.length)
        val middlePortion = if (middleEnd > middleStart) {
            remaining.substring(middleStart, middleEnd).trim()
        } else ""

        val endPortion = trimmed.takeLast(1000).trimStart()

        val sb = StringBuilder()
        sb.append(topPortion)
        if (middlePortion.isNotBlank()) {
            sb.append("\n\n[... Core Body Excerpt ...]\n")
            sb.append(middlePortion)
        }
        if (endPortion.isNotBlank()) {
            sb.append("\n\n[... Concluding Summary & Takeaways ...]\n")
            sb.append(endPortion)
        }
        return sb.toString()
    }

    /**
     * Generates a structured executive summary in Lite Mode (~200 MB RAM):
     * uses all-MiniLM-L6-v2 INT8 embeddings + Maximal Marginal Relevance (MMR)
     * to select central, non-redundant sentences across the whole document.
     */
    private suspend fun generateStructuredSummary(file: FileItem, content: String): String {
        val cleanSentences = ExtractiveSummarizer.splitCleanSentences(content)
        val sampled = ExtractiveSummarizer.sampleRepresentativeSentences(cleanSentences, maxCount = 28)

        textEmbeddingModel.loadModel()
        val usedNeuralMmr = textEmbeddingModel.isNeuralOnnxActive && sampled.size >= 4

        val selectedIndices = if (usedNeuralMmr) {
            val embeddings = sampled.map { textEmbeddingModel.embed(it) }
            ExtractiveSummarizer.selectKeySentencesMmr(sampled, embeddings, maxSentences = 5)
        } else {
            emptyList()
        }

        val sb = StringBuilder()
        sb.append("📄 **Executive Summary: ${file.name}**\n\n")

        val cleanLine: (String) -> String = { raw ->
            raw.replace(Regex("^[•\\-→*\\d.]+\\s*"), "").trim().trimEnd('.')
        }

        if (selectedIndices.isNotEmpty()) {
            val overviewText = cleanSentences.firstOrNull { cleanLine(it).length >= 35 }
                ?.let(cleanLine)
                ?: cleanLine(sampled[selectedIndices.first()])
            sb.append("📌 **Overview & Core Objective**:\n")
            sb.append("$overviewText.\n\n")

            val highlights = selectedIndices
                .map { cleanLine(sampled[it]) }
                .filter { it.length > 20 && !it.equals(overviewText, ignoreCase = true) }
                .distinct()
                .take(4)

            if (highlights.isNotEmpty()) {
                sb.append("🔑 **Key Takeaways (Neural Extractive MMR)**:\n")
                for (h in highlights) {
                    sb.append("• $h.\n")
                }
                sb.append("\n")
            }
        } else {
            val topSentences = cleanSentences.take(2).map(cleanLine).filter { it.isNotBlank() }
            val overview = if (topSentences.isNotEmpty()) {
                topSentences.joinToString(". ") + "."
            } else {
                content.take(220).trim()
            }
            sb.append("📌 **Overview & Core Objective**:\n$overview\n\n")

            val highlights = cleanSentences.drop(2).take(4).map(cleanLine).filter { it.length > 25 }.distinct()
            if (highlights.isNotEmpty()) {
                sb.append("🔑 **Key Highlights**:\n")
                for (h in highlights) {
                    sb.append("• $h.\n")
                }
                sb.append("\n")
            }
        }

        sb.append("📊 **Document Scope**:\n")
        sb.append("• Location: `${file.path}` (${file.formattedSize})\n")

        if (usedNeuralMmr) {
            sb.append("*(Summarized locally with all-MiniLM-L6-v2 INT8 MMR • Lite Mode)*\n")
        } else {
            sb.append("*(Extracted 100% locally on-device)*\n")
        }
        return sb.toString()
    }
}
