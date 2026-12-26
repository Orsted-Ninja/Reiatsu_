package com.storagesense.app.domain.usecase

import com.storagesense.app.domain.model.FileCategory
import com.storagesense.app.domain.model.FileItem
import com.storagesense.app.domain.model.SearchResult
import com.storagesense.app.domain.model.SearchSource
import com.storagesense.app.domain.repository.SearchRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HybridSearchUseCaseTest {

    @Test
    fun testImageSearchForwardsNonEmptyQuery() = runBlocking {
        var capturedImageQuery: String? = null
        var capturedHybridQuery: String? = null

        val fakeRepo = object : SearchRepository {
            override suspend fun searchBm25(query: String, limit: Int) = emptyList<SearchResult>()
            override suspend fun searchVector(queryVector: FloatArray, limit: Int) = emptyList<SearchResult>()
            override suspend fun searchImagesByClip(queryVector: FloatArray, limit: Int) = emptyList<SearchResult>()
            override suspend fun searchImages(query: String, limit: Int): List<SearchResult> {
                capturedImageQuery = query
                return listOf(
                    SearchResult(
                        file = FileItem(
                            id = 1L,
                            path = "/storage/emulated/0/Pictures/passport.jpg",
                            name = "passport.jpg",
                            extension = "jpg",
                            sizeBytes = 2048L,
                            lastModifiedEpochMs = 1000L,
                            category = FileCategory.IMAGE_PHOTO
                        ),
                        score = 0.9f,
                        source = SearchSource.IMAGE_OCR
                    )
                )
            }
            override suspend fun searchHybrid(query: String, queryVector: FloatArray?, limit: Int): List<SearchResult> {
                capturedHybridQuery = query
                return emptyList()
            }
            override suspend fun indexDocumentText(fileId: Long, filename: String, textChunks: List<String>, embeddings: List<FloatArray>?) {}
            override suspend fun indexImage(fileId: Long, ocrText: String, clipEmbedding: FloatArray?) {}
            override suspend fun removeIndicesForFile(fileId: Long) {}
        }

        val useCase = HybridSearchUseCase(fakeRepo)
        val results = useCase(query = "passport photo", isImageSearch = true)

        assertEquals("passport photo", capturedImageQuery)
        assertEquals(null, capturedHybridQuery)
        assertEquals(1, results.size)
        assertTrue(useCase(query = "   ", isImageSearch = true).isEmpty())
    }
}
