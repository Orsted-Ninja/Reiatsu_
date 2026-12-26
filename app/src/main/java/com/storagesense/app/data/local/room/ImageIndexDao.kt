package com.storagesense.app.data.local.room

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.storagesense.app.data.local.room.entity.ImageIndexEntity

@Dao
abstract class ImageIndexDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun insertOrUpdate(imageIndex: ImageIndexEntity): Long

    @Query("SELECT * FROM image_indices WHERE fileId = :fileId LIMIT 1")
    abstract suspend fun getByFileId(fileId: Long): ImageIndexEntity?

    @Query("SELECT * FROM image_indices WHERE clipEmbedding IS NOT NULL")
    abstract suspend fun getAllWithEmbeddings(): List<ImageIndexEntity>

    @Query("SELECT * FROM image_indices WHERE ocrText LIKE '%' || :escapedQuery || '%' ESCAPE '\\' LIMIT 100")
    abstract suspend fun searchOcrTextRaw(escapedQuery: String): List<ImageIndexEntity>

    suspend fun searchOcrText(query: String): List<ImageIndexEntity> =
        searchOcrTextRaw(query.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_"))

    @Query("SELECT * FROM image_indices WHERE isScreenshot = 1")
    abstract suspend fun getScreenshots(): List<ImageIndexEntity>

    @Query("SELECT * FROM image_indices WHERE hasHandwrittenNotes = 1")
    abstract suspend fun getHandwrittenNotes(): List<ImageIndexEntity>

    @Query("DELETE FROM image_indices WHERE fileId = :fileId")
    abstract suspend fun deleteForFile(fileId: Long)
}
