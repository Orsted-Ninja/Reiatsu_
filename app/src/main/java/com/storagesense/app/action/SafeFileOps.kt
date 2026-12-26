package com.storagesense.app.action

import android.content.Context
import android.os.Environment
import com.storagesense.app.domain.model.FileItem
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

data class TrashRecord(
    val originalPath: String,
    val trashPath: String,
    val movedEpochMs: Long
)

@Singleton
class SafeFileOps @Inject constructor(
    @ApplicationContext private val context: Context
) {
    companion object {
        const val TRASH_DIR_NAME = ".storagesense/trash"
        const val MAX_RETENTION_DAYS = 30

        internal fun isTrashEntryExpired(fileName: String, fileLastModifiedMs: Long, cutoffMs: Long): Boolean {
            val stagedAtMs = parseTrashTimestampMs(fileName)
            val effectiveMs = stagedAtMs ?: fileLastModifiedMs
            return effectiveMs in 1L until cutoffMs
        }

        private fun parseTrashTimestampMs(fileName: String): Long? {
            if (fileName.length < 16 || fileName[8] != '_' || fileName[15] != '_') return null
            return try {
                val sdf = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).apply { isLenient = false }
                sdf.parse(fileName.substring(0, 15))?.time
            } catch (_: Exception) {
                null
            }
        }
    }

    fun getTrashDirectory(): File {
        val external = Environment.getExternalStorageDirectory()
        val trash = if (external != null && external.exists()) {
            File(external, TRASH_DIR_NAME)
        } else {
            File(context.filesDir, TRASH_DIR_NAME)
        }
        if (!trash.exists()) {
            trash.mkdirs()
        }
        try {
            val nomedia = File(trash, ".nomedia")
            if (!nomedia.exists()) nomedia.createNewFile()
        } catch (_: Exception) {}
        return trash
    }

    /**
     * Reversible move to trash staging directory
     */
    suspend fun moveToTrash(fileItem: FileItem): TrashRecord? = withContext(Dispatchers.IO) {
        val srcFile = File(fileItem.path)
        if (!srcFile.exists()) return@withContext null

        val trashDir = getTrashDirectory()
        val now = System.currentTimeMillis()
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(now))
        val uniqueName = "${timestamp}_${UUID.randomUUID().toString().take(6)}_${srcFile.name}"
        val destFile = File(trashDir, uniqueName)

        val success = moveFile(srcFile, destFile)
        if (success) {
            // Preserve true trash-staged time instead of source file's old mtime so 30d expiry doesn't delete it immediately
            try { destFile.setLastModified(now) } catch (_: Exception) {}
            try {
                android.media.MediaScannerConnection.scanFile(
                    context,
                    arrayOf(fileItem.path),
                    null,
                    null
                )
            } catch (_: Exception) {}
            TrashRecord(
                originalPath = fileItem.path,
                trashPath = destFile.absolutePath,
                movedEpochMs = now
            )
        } else {
            null
        }
    }

    /**
     * Restores a trashed file to its original location
     */
    suspend fun restoreFromTrash(trashPath: String, originalPath: String): Boolean = withContext(Dispatchers.IO) {
        val trashFile = File(trashPath)
        if (!trashFile.exists()) return@withContext false

        var destFile = File(originalPath)
        val parent = destFile.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        if (destFile.exists()) {
            val base = destFile.nameWithoutExtension
            val ext = destFile.extension
            val suffix = SimpleDateFormat("HHmmss", Locale.US).format(Date())
            val newName = if (ext.isNotEmpty()) "${base}_restored_$suffix.$ext" else "${base}_restored_$suffix"
            destFile = File(parent ?: trashFile.parentFile, newName)
        }

        val moved = moveFile(trashFile, destFile)
        if (moved) {
            try {
                android.media.MediaScannerConnection.scanFile(
                    context,
                    arrayOf(destFile.absolutePath),
                    null,
                    null
                )
            } catch (_: Exception) {}
        }
        moved
    }

    /**
     * Explicit permanent delete (only after separate explicit user approval)
     */
    suspend fun permanentlyDelete(path: String): Boolean = withContext(Dispatchers.IO) {
        val file = File(path)
        !file.exists() || file.delete()
    }

    fun getTrashStats(): Pair<Int, Long> {
        val dir = getTrashDirectory()
        val files = dir.listFiles()?.filter { it.isFile && !it.name.equals(".nomedia", ignoreCase = true) }
            ?: return Pair(0, 0L)
        val count = files.size
        val totalBytes = files.sumOf { it.length() }
        return Pair(count, totalBytes)
    }

    suspend fun emptyTrash(): Int = withContext(Dispatchers.IO) {
        val dir = getTrashDirectory()
        val files = dir.listFiles() ?: return@withContext 0
        var deleted = 0
        for (f in files) {
            if (!f.name.equals(".nomedia", ignoreCase = true) && f.delete()) deleted++
        }
        deleted
    }

    /**
     * Removes staged trash files older than [maxAgeDays] and returns deleted paths.
     */
    suspend fun purgeExpiredTrash(maxAgeDays: Int = MAX_RETENTION_DAYS): List<String> = withContext(Dispatchers.IO) {
        val dir = getTrashDirectory()
        val files = dir.listFiles() ?: return@withContext emptyList()
        val cutoffMs = System.currentTimeMillis() - (maxAgeDays.toLong() * 24L * 60L * 60L * 1000L)
        val removedPaths = mutableListOf<String>()
        for (f in files) {
            if (f.isFile && !f.name.equals(".nomedia", ignoreCase = true) &&
                isTrashEntryExpired(f.name, f.lastModified(), cutoffMs)
            ) {
                val path = f.absolutePath
                if (f.delete()) {
                    removedPaths.add(path)
                }
            }
        }
        removedPaths
    }

    private fun moveFile(src: File, dest: File): Boolean {
        if (src.renameTo(dest)) {
            return true
        }

        // Fallback to copy + verified delete; clean up partial/uncommitted dest if either fails
        return try {
            FileInputStream(src).use { input ->
                FileOutputStream(dest).use { output ->
                    input.copyTo(output)
                }
            }
            if (src.delete()) {
                true
            } else {
                dest.delete()
                false
            }
        } catch (_: Exception) {
            dest.delete()
            false
        }
    }
}
