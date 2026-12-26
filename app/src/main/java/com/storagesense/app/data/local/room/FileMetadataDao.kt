package com.storagesense.app.data.local.room

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Upsert
import com.storagesense.app.data.local.room.entity.FileMetadataEntity
import kotlinx.coroutines.flow.Flow

@Dao
abstract class FileMetadataDao {
    @Upsert
    abstract suspend fun insertOrUpdate(file: FileMetadataEntity): Long

    @Upsert
    abstract suspend fun insertAll(files: List<FileMetadataEntity>): List<Long>

    @Query("SELECT * FROM file_metadata WHERE id = :id LIMIT 1")
    abstract suspend fun getById(id: Long): FileMetadataEntity?

    @Query("SELECT * FROM file_metadata WHERE id IN (:ids)")
    abstract suspend fun getByIds(ids: List<Long>): List<FileMetadataEntity>

    @Query("SELECT * FROM file_metadata WHERE path = :path LIMIT 1")
    abstract suspend fun getByPath(path: String): FileMetadataEntity?

    @Query("SELECT * FROM file_metadata WHERE path IN (:paths)")
    abstract suspend fun getByPaths(paths: List<String>): List<FileMetadataEntity>

    @Query("SELECT * FROM file_metadata WHERE id > :afterId ORDER BY id ASC LIMIT :limit")
    protected abstract suspend fun getAllPage(afterId: Long, limit: Int): List<FileMetadataEntity>

    suspend fun getAll(): List<FileMetadataEntity> {
        val result = mutableListOf<FileMetadataEntity>()
        var afterId = 0L
        while (result.size < 25_000) {
            val page = getAllPage(afterId, 1000)
            if (page.isEmpty()) break
            result.addAll(page)
            afterId = page.last().id
            if (page.size < 1000) break
        }
        return result.sortedByDescending { it.lastModifiedEpochMs }
    }

    @Query("SELECT * FROM file_metadata ORDER BY lastModifiedEpochMs DESC LIMIT 2000")
    abstract fun observeAll(): Flow<List<FileMetadataEntity>>

    @Query("SELECT * FROM file_metadata WHERE sha256Hash = :hash")
    abstract suspend fun getByHash(hash: String): List<FileMetadataEntity>

    @Query("SELECT * FROM file_metadata WHERE sha256Hash IS NOT NULL AND sha256Hash != ''")
    abstract suspend fun getAllWithHashes(): List<FileMetadataEntity>

    @Query("SELECT * FROM file_metadata WHERE sha256Hash IN (SELECT sha256Hash FROM file_metadata WHERE sha256Hash IS NOT NULL AND sha256Hash != '' GROUP BY sha256Hash HAVING COUNT(*) > 1) ORDER BY sizeBytes DESC")
    abstract suspend fun getDuplicateCandidates(): List<FileMetadataEntity>

    @Query("SELECT * FROM file_metadata WHERE category = :category AND id > :afterId ORDER BY id ASC LIMIT :limit")
    protected abstract suspend fun getByCategoryPage(category: String, afterId: Long, limit: Int): List<FileMetadataEntity>

    suspend fun getByCategory(category: String): List<FileMetadataEntity> {
        val result = mutableListOf<FileMetadataEntity>()
        var afterId = 0L
        while (result.size < 10_000) {
            val page = getByCategoryPage(category, afterId, 1000)
            if (page.isEmpty()) break
            result.addAll(page)
            afterId = page.last().id
            if (page.size < 1000) break
        }
        return result.sortedByDescending { it.lastModifiedEpochMs }
    }

    @Query("SELECT COUNT(*) FROM file_metadata")
    abstract suspend fun getCount(): Int

    @Query("SELECT COALESCE(SUM(sizeBytes), 0) FROM file_metadata")
    abstract suspend fun getTotalStorageBytes(): Long

    @Query("UPDATE file_metadata SET path = :newPath WHERE id = :id")
    abstract suspend fun updatePath(id: Long, newPath: String)

    @Query("UPDATE file_metadata SET isImportant = :isImportant WHERE id = :id")
    abstract suspend fun setImportant(id: Long, isImportant: Boolean)

    @Query("DELETE FROM file_metadata WHERE id = :id")
    abstract suspend fun deleteById(id: Long)

    @Query("SELECT * FROM file_metadata WHERE sizeBytes >= :minBytes ORDER BY sizeBytes DESC LIMIT :limit")
    abstract suspend fun getFilesLargerThan(minBytes: Long, limit: Int = 50): List<FileMetadataEntity>

    @Query("SELECT * FROM file_metadata ORDER BY sizeBytes DESC LIMIT :limit")
    abstract suspend fun getLargestFiles(limit: Int = 20): List<FileMetadataEntity>

    @Query("SELECT * FROM file_metadata WHERE lastModifiedEpochMs >= :sinceEpochMs ORDER BY lastModifiedEpochMs DESC LIMIT :limit")
    abstract suspend fun getRecentFiles(sinceEpochMs: Long, limit: Int = 50): List<FileMetadataEntity>

    @Query("SELECT * FROM file_metadata WHERE path LIKE '%' || :folderKeyword || '%' ORDER BY sizeBytes DESC LIMIT :limit")
    abstract suspend fun getFilesByFolderKeyword(folderKeyword: String, limit: Int = 50): List<FileMetadataEntity>

    @Query("SELECT * FROM file_metadata WHERE path LIKE '%' || :folderKeyword || '%' AND category = :category ORDER BY sizeBytes DESC LIMIT :limit")
    abstract suspend fun getFilesByFolderAndCategory(folderKeyword: String, category: String, limit: Int = 50): List<FileMetadataEntity>

    @Query("DELETE FROM file_metadata WHERE path = :path")
    abstract suspend fun deleteByPath(path: String)

    @Query("DELETE FROM file_metadata WHERE path = :prefix OR path LIKE :escapedPrefix || '/%' ESCAPE '\\'")
    abstract suspend fun deleteByPathPrefix(prefix: String, escapedPrefix: String = prefix.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")): Int
}
