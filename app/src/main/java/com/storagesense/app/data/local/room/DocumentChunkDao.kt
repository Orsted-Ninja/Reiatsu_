package com.storagesense.app.data.local.room

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.storagesense.app.data.local.room.entity.DocumentChunkEntity

@Dao
abstract class DocumentChunkDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun insertChunk(chunk: DocumentChunkEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun insertAll(chunks: List<DocumentChunkEntity>)

    @Query("SELECT * FROM document_chunks WHERE fileId = :fileId ORDER BY chunkIndex ASC")
    abstract suspend fun getChunksForFile(fileId: Long): List<DocumentChunkEntity>

    @Query("SELECT * FROM document_chunks WHERE embedding IS NOT NULL AND id > :afterId ORDER BY id ASC LIMIT :limit")
    protected abstract suspend fun getEmbeddedPage(afterId: Long, limit: Int): List<DocumentChunkEntity>

    suspend fun getAllChunksWithEmbeddings(): List<DocumentChunkEntity> {
        val result = mutableListOf<DocumentChunkEntity>()
        var afterId = 0L
        while (result.size < 4000) {
            val page = getEmbeddedPage(afterId, 250)
            if (page.isEmpty()) break
            result.addAll(page)
            afterId = page.last().id
            if (page.size < 250) break
        }
        return result
    }

    @Query("SELECT COUNT(*) FROM document_chunks WHERE embedding IS NOT NULL")
    abstract suspend fun getEmbeddedChunkCount(): Int

    @Query("DELETE FROM document_chunks WHERE fileId = :fileId")
    abstract suspend fun deleteForFile(fileId: Long)

    @Query("SELECT COUNT(*) FROM document_chunks")
    abstract suspend fun getTotalChunkCount(): Int

    @Query("SELECT DISTINCT fileId FROM document_chunks")
    abstract suspend fun getChunkedFileIds(): List<Long>
}
