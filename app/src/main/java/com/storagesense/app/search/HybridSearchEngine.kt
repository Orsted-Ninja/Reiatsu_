package com.storagesense.app.search

import com.storagesense.app.ai.clip.MobileCLIPModel
import com.storagesense.app.ai.embedding.TextEmbeddingModel
import com.storagesense.app.data.local.room.DocumentChunkDao
import com.storagesense.app.data.local.room.FileMetadataDao
import com.storagesense.app.data.local.room.ImageIndexDao
import com.storagesense.app.domain.model.FileCategory
import com.storagesense.app.domain.model.SearchResult
import com.storagesense.app.domain.model.SearchSource
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class HybridSearchEngine @Inject constructor(
    private val bm25Engine: Bm25SearchEngine,
    private val vectorEngine: VectorSearchEngine,
    private val textEmbeddingModel: TextEmbeddingModel,
    @Suppress("unused") private val mobileClipModel: MobileCLIPModel,
    private val chunkDao: DocumentChunkDao,
    private val imageIndexDao: ImageIndexDao,
    private val fileMetadataDao: FileMetadataDao
) {
    /**
     * Executes BM25 + Vector (when chunk embeddings exist), fusing them with RRF (k=60).
     */
    suspend fun searchHybrid(
        query: String,
        queryVector: FloatArray? = null,
        limit: Int = 30
    ): List<SearchResult> = coroutineScope {
        val hasEmbeddedChunks = queryVector != null || chunkDao.getEmbeddedChunkCount() > 0

        val bm25Deferred = async { bm25Engine.search(query, limit = 50) }
        val vectorDeferred = async {
            if (!hasEmbeddedChunks) {
                emptyList()
            } else {
                val vec = queryVector ?: textEmbeddingModel.embed(query)
                vectorEngine.search(vec, limit = 50)
            }
        }

        val bm25Results = bm25Deferred.await()
        val vectorResults = vectorDeferred.await()

        if (bm25Results.isEmpty() && vectorResults.isEmpty()) {
            return@coroutineScope emptyList()
        }

        if (bm25Results.isEmpty()) return@coroutineScope vectorResults.take(limit)
        if (vectorResults.isEmpty()) return@coroutineScope bm25Results.take(limit)

        val fused = RrfFusion.fuse(listOf(bm25Results, vectorResults), limit = limit)
        val topBm25 = bm25Results.firstOrNull()
        if (topBm25 != null && topBm25.matchedSnippet?.startsWith("Exact match:") == true) {
            val list = fused.toMutableList()
            list.removeAll { it.file.id == topBm25.file.id }
            listOf(topBm25) + list.take(limit - 1)
        } else {
            fused
        }
    }

    /**
     * Searches images using MobileCLIP embeddings and OCR text
     */
    /**
     * Searches images via OCR text matches, BM25 FTS image/label index, and ML Kit visual labels.
     */
    suspend fun searchImages(query: String, limit: Int = 30): List<SearchResult> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        val results = mutableListOf<SearchResult>()

        // 1. Direct OCR text matches in image_indices
        val ocrMatches = imageIndexDao.searchOcrText(trimmed)
        if (ocrMatches.isNotEmpty()) {
            val ocrFilesById = HashMap<Long, com.storagesense.app.data.local.room.entity.FileMetadataEntity>()
            for (chunk in ocrMatches.map { it.fileId }.distinct().chunked(450)) {
                fileMetadataDao.getByIds(chunk).forEach { ocrFilesById[it.id] = it }
            }
            for (match in ocrMatches) {
                val file = ocrFilesById[match.fileId] ?: continue
                results.add(
                    SearchResult(
                        file = file.toDomain(),
                        matchedSnippet = match.ocrText.take(150),
                        score = 0.88f,
                        source = SearchSource.IMAGE_OCR
                    )
                )
            }
        }

        // 2. Unified image BM25 + ML Kit label / filename matching
        val bm25ImageHits = bm25Engine.search(trimmed, limit = limit * 2)
            .filter { it.file.category == FileCategory.IMAGE_PHOTO || it.file.category == FileCategory.IMAGE_SCREENSHOT }
        results.addAll(bm25ImageHits)

        val tokens = trimmed.lowercase().split(Regex("\\s+")).filter { it.length >= 2 }
        if (tokens.isNotEmpty()) {
            val allImgs = fileMetadataDao.getByCategory("IMAGE_PHOTO") + fileMetadataDao.getByCategory("IMAGE_SCREENSHOT")
            for (entity in allImgs) {
                val labels = entity.imageLabels.lowercase()
                val name = entity.name.lowercase()
                val matchCount = tokens.count { tok -> labels.contains(tok) || name.contains(tok) }
                if (matchCount > 0) {
                    val domain = entity.toDomain()
                    val visible = domain.imageLabels.filterNot { it.startsWith("_") }
                    results.add(
                        SearchResult(
                            file = domain,
                            matchedSnippet = if (visible.isNotEmpty()) "Labels: ${visible.joinToString(", ")}" else domain.name,
                            score = (0.45f + 0.15f * matchCount).coerceAtMost(0.92f),
                            source = SearchSource.IMAGE_CLIP
                        )
                    )
                }
            }
        }

        results.sortByDescending { it.score }
        return results.distinctBy { it.file.id }.take(limit)
    }
}
