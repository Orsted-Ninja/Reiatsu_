package com.storagesense.app.ai.face

import android.content.Context
import com.storagesense.app.data.local.room.FaceClusterDao
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min
import kotlin.math.sqrt

object FaceClusterHelper {
    private const val PREFS_NAME = "storagesense_prefs"
    private const val KEY_SFACE_V2_MIGRATED = "sface_v2_aligned_bgr"
    private val clusterMutex = Mutex()

    suspend fun ensureV2ResetIfNeeded(context: Context, faceClusterDao: FaceClusterDao) {
        clusterMutex.withLock {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (!prefs.getBoolean(KEY_SFACE_V2_MIGRATED, false)) {
                faceClusterDao.clearAll()
                prefs.edit().putBoolean(KEY_SFACE_V2_MIGRATED, true).apply()
            }
        }
    }

    suspend fun clusterAndPersist(faceClusterDao: FaceClusterDao, faceClusterer: FaceClusterer) {
        clusterMutex.withLock {
            val allFaces = faceClusterDao.getAllFaces()
            if (allFaces.isEmpty()) return

            val entityById = allFaces.associateBy { it.id }
            val floatEmbeddings = allFaces.map { entity ->
                val buffer = ByteBuffer.wrap(entity.faceEmbedding).order(ByteOrder.BIG_ENDIAN).asFloatBuffer()
                val array = FloatArray(buffer.capacity())
                buffer.get(array)
                Pair(entity.id, array)
            }
            val clusters = faceClusterer.clusterFaces(floatEmbeddings)
            for ((clusterId, faceIds) in clusters) {
                // Preserve any user-assigned personName across re-clustering via majority vote
                val nameVotes = faceIds.mapNotNull { entityById[it]?.personName?.takeIf { n -> n.isNotBlank() } }
                val resolvedName = nameVotes.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
                for (idChunk in faceIds.chunked(450)) {
                    faceClusterDao.updateClusterBatch(idChunk, clusterId, resolvedName)
                }
            }
        }
    }
}

class FaceClusterer(private val threshold: Float = 0.42f) {

    /**
     * Groups face embeddings using equal-weighted normalized running centroids and an anchor guard
     * to prevent chain drift. Clusters are ordered by size descending (Person 1 = largest group).
     */
    fun clusterFaces(embeddings: List<Pair<Long, FloatArray>>): Map<Int, List<Long>> {
        if (embeddings.isEmpty()) return emptyMap()

        data class ClusterInfo(
            val anchor: FloatArray,
            val sumVector: FloatArray,
            val centroid: FloatArray,
            val faceIds: MutableList<Long>
        )

        val clusters = mutableListOf<ClusterInfo>()

        for ((faceId, rawEmbedding) in embeddings) {
            val embedding = rawEmbedding.clone()
            normalizeInPlace(embedding)

            var bestClusterIdx = -1
            var bestSimilarity = -1.0f

            for ((idx, cluster) in clusters.withIndex()) {
                val centroidSim = dotUnit(embedding, cluster.centroid)
                val anchorSim = dotUnit(embedding, cluster.anchor)
                if (centroidSim >= threshold && anchorSim >= (threshold - 0.06f) && centroidSim > bestSimilarity) {
                    bestSimilarity = centroidSim
                    bestClusterIdx = idx
                }
            }

            if (bestClusterIdx != -1) {
                val cluster = clusters[bestClusterIdx]
                cluster.faceIds.add(faceId)
                for (i in cluster.sumVector.indices) {
                    cluster.sumVector[i] += embedding[i]
                    cluster.centroid[i] = cluster.sumVector[i]
                }
                normalizeInPlace(cluster.centroid)
            } else {
                clusters.add(ClusterInfo(embedding.clone(), embedding.clone(), embedding, mutableListOf(faceId)))
            }
        }

        val sortedClusters = clusters.sortedByDescending { it.faceIds.size }
        val result = linkedMapOf<Int, List<Long>>()
        for ((idx, cluster) in sortedClusters.withIndex()) {
            result[idx + 1] = cluster.faceIds
        }
        return result
    }

    private fun normalizeInPlace(v: FloatArray) {
        var sumSquares = 0f
        for (x in v) sumSquares += x * x
        val norm = sqrt(sumSquares)
        if (norm > 0f) {
            for (i in v.indices) v[i] /= norm
        }
    }

    private fun dotUnit(a: FloatArray, b: FloatArray): Float {
        var dot = 0f
        val len = min(a.size, b.size)
        for (i in 0 until len) dot += a[i] * b[i]
        return dot
    }
}
