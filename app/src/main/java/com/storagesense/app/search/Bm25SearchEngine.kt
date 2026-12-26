package com.storagesense.app.search

import com.storagesense.app.data.local.room.FileMetadataDao
import com.storagesense.app.data.local.room.SearchDao
import com.storagesense.app.domain.model.SearchResult
import com.storagesense.app.domain.model.SearchSource
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class Bm25SearchEngine @Inject constructor(
    private val searchDao: SearchDao,
    private val fileMetadataDao: FileMetadataDao
) {
    suspend fun search(query: String, limit: Int = 50): List<SearchResult> {
        if (query.isBlank()) return emptyList()

        val matches = searchDao.searchBm25(query, limit)
        if (matches.isEmpty()) return emptyList()

        val entityById = HashMap<Long, com.storagesense.app.data.local.room.entity.FileMetadataEntity>(matches.size)
        for (idChunk in matches.map { it.fileId }.distinct().chunked(450)) {
            fileMetadataDao.getByIds(idChunk).forEach { entityById[it.id] = it }
        }

        val results = ArrayList<SearchResult>(matches.size)
        for (match in matches) {
            val fileEntity = entityById[match.fileId] ?: continue
            // Clamp non-negative so penalized hits cannot wrap through negative denominator
            val safeBm25 = match.bm25Score.coerceAtLeast(0f)
            val normalizedScore = (safeBm25 / (safeBm25 + 50.0f)).coerceIn(0.12f, 0.98f)

            results.add(
                SearchResult(
                    file = fileEntity.toDomain(),
                    matchedSnippet = match.snippet,
                    score = normalizedScore,
                    source = SearchSource.BM25,
                    pageOrSlideNumber = match.pageNumber
                )
            )
        }

        return results
    }
}
