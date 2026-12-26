package com.storagesense.app.search

import com.storagesense.app.domain.model.SearchResult
import com.storagesense.app.domain.model.SearchSource

object RrfFusion {

    const val DEFAULT_K = 60

    /**
     * Merges multiple ranked lists of SearchResults using Reciprocal Rank Fusion (RRF).
     * Score for each document: sum(1 / (k + rank))
     */
    fun fuse(
        rankedLists: List<List<SearchResult>>,
        k: Int = DEFAULT_K,
        limit: Int = 30
    ): List<SearchResult> {
        val rrfScores = mutableMapOf<Long, Float>()
        val fileMap = mutableMapOf<Long, SearchResult>()

        for (list in rankedLists) {
            val distinctList = list.distinctBy { it.file.id }
            for ((rankIndex, item) in distinctList.withIndex()) {
                val fileId = item.file.id
                val rank = rankIndex + 1 // 1-indexed
                val reciprocalScore = 1.0f / (k + rank)

                rrfScores[fileId] = (rrfScores[fileId] ?: 0f) + reciprocalScore

                // Keep snippet with highest individual confidence
                val existing = fileMap[fileId]
                if (existing == null || item.score > existing.score) {
                    fileMap[fileId] = item
                }
            }
        }

        val nonEmptyListCount = rankedLists.count { it.isNotEmpty() }.coerceAtLeast(1)
        val theoreticalMaxRrf = nonEmptyListCount.toFloat() / (k + 1.0f)

        val sortedFileIds = rrfScores.entries
            .sortedByDescending { entry ->
                // Break exact RRF ties using highest individual engine score
                entry.value + ((fileMap[entry.key]?.score ?: 0f) * 0.0005f)
            }
            .take(limit)

        var prevScore = 1.0f
        return sortedFileIds.mapNotNull { entry ->
            val baseResult = fileMap[entry.key] ?: return@mapNotNull null
            val rrfNorm = (entry.value / theoreticalMaxRrf).coerceIn(0f, 1f)
            val rawCalibrated = (0.50f * rrfNorm + 0.50f * baseResult.score.coerceIn(0f, 1f))
                .coerceIn(0.10f, 0.99f)
            val displayScore = minOf(rawCalibrated, prevScore)
            prevScore = displayScore

            baseResult.copy(
                score = displayScore,
                source = SearchSource.HYBRID_RRF
            )
        }
    }
}
