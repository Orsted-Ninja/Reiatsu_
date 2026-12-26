package com.storagesense.app.action

import com.storagesense.app.data.local.room.ActionLogDao
import com.storagesense.app.data.local.room.DocumentChunkDao
import com.storagesense.app.data.local.room.FaceClusterDao
import com.storagesense.app.data.local.room.FileMetadataDao
import com.storagesense.app.data.local.room.ImageIndexDao
import com.storagesense.app.data.local.room.SearchDao
import com.storagesense.app.data.local.room.entity.ActionLogEntity
import com.storagesense.app.data.local.room.entity.FileMetadataEntity
import com.storagesense.app.domain.model.ActionProposal
import com.storagesense.app.domain.model.ActionResult
import com.storagesense.app.domain.model.ActionType
import com.storagesense.app.domain.model.FileCategory
import com.storagesense.app.domain.model.FileItem
import com.storagesense.app.domain.repository.ActionRepository
import com.storagesense.app.indexing.FileScanner
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ActionEngine @Inject constructor(
    private val safeFileOps: SafeFileOps,
    private val actionLogDao: ActionLogDao,
    private val fileMetadataDao: FileMetadataDao,
    private val searchDao: SearchDao,
    private val chunkDao: DocumentChunkDao,
    private val imageIndexDao: ImageIndexDao,
    private val faceClusterDao: FaceClusterDao,
    private val fileScanner: FileScanner
) : ActionRepository {

    private val _actionEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 16)
    val actionEvents: SharedFlow<Unit> = _actionEvents.asSharedFlow()

    fun notifyMutated() {
        _actionEvents.tryEmit(Unit)
    }

    fun proposeTrash(files: List<FileItem>, reason: String = "Move to Trash"): ActionProposal {
        return ActionProposal(
            actionId = UUID.randomUUID().toString(),
            actionType = ActionType.MOVE_TO_TRASH,
            description = reason,
            targetFiles = files
        )
    }

    fun proposePermanentDelete(files: List<FileItem>, reason: String = "Permanent Delete"): ActionProposal {
        return ActionProposal(
            actionId = UUID.randomUUID().toString(),
            actionType = ActionType.PERMANENT_DELETE,
            description = reason,
            targetFiles = files
        )
    }

    override suspend fun executeAction(proposal: ActionProposal): ActionResult {
        var reclaimed = 0L
        var count = 0

        when (proposal.actionType) {
            ActionType.MOVE_TO_TRASH -> {
                for (file in proposal.targetFiles) {
                    val record = safeFileOps.moveToTrash(file)
                    if (record != null) {
                        count++
                        reclaimed += file.sizeBytes

                        actionLogDao.insertLog(
                            ActionLogEntity(
                                actionId = proposal.actionId,
                                actionType = ActionType.MOVE_TO_TRASH.name,
                                originalPath = record.originalPath,
                                trashPath = record.trashPath,
                                fileSize = file.sizeBytes
                            )
                        )
                        removeMetadataAndIndices(file.path, file.id)
                    }
                }
            }
            ActionType.PERMANENT_DELETE -> {
                for (file in proposal.targetFiles) {
                    val existed = File(file.path).exists()
                    val deleted = safeFileOps.permanentlyDelete(file.path)
                    if (deleted) {
                        if (existed) {
                            count++
                            reclaimed += file.sizeBytes
                        }
                        removeMetadataAndIndices(file.path, file.id)
                    }
                }
            }
            ActionType.RESTORE_FROM_TRASH -> {
                return undoLastAction() ?: ActionResult(
                    actionId = proposal.actionId,
                    success = false,
                    affectedFilesCount = 0,
                    reclaimedBytes = 0,
                    message = "No actions to restore",
                    undoAvailable = false
                )
            }
        }

        if (count > 0) notifyMutated()

        return ActionResult(
            actionId = proposal.actionId,
            success = count > 0,
            affectedFilesCount = count,
            reclaimedBytes = reclaimed,
            message = "Successfully processed $count files (${formatBytes(reclaimed)})",
            undoAvailable = proposal.actionType == ActionType.MOVE_TO_TRASH && count > 0
        )
    }

    private suspend fun removeMetadataAndIndices(path: String, hintFileId: Long) {
        val existingId = fileMetadataDao.getByPath(path)?.id ?: hintFileId
        fileMetadataDao.deleteByPath(path)
        faceClusterDao.deleteByPath(path)
        if (existingId != 0L) {
            searchDao.removeIndicesForFile(existingId)
            chunkDao.deleteForFile(existingId)
            imageIndexDao.deleteForFile(existingId)
        }
    }

    override suspend fun undoLastAction(): ActionResult? {
        val lastLog = actionLogDao.getLastAction() ?: return null
        val logs = actionLogDao.getByActionId(lastLog.actionId)

        var restoredCount = 0
        var restoredBytes = 0L

        for (log in logs) {
            val trashPath = log.trashPath ?: continue
            val restored = safeFileOps.restoreFromTrash(trashPath, log.originalPath)
            if (restored) {
                restoredCount++
                restoredBytes += log.fileSize

                val restoredFile = File(log.originalPath)
                if (restoredFile.exists()) {
                    val ext = restoredFile.extension.lowercase()
                    val insertedId = fileMetadataDao.insertOrUpdate(
                        FileMetadataEntity(
                            path = restoredFile.absolutePath,
                            name = restoredFile.name,
                            extension = ext,
                            sizeBytes = restoredFile.length(),
                            lastModifiedEpochMs = restoredFile.lastModified(),
                            sha256Hash = null,
                            category = FileCategory.fromExtension(ext).name,
                            isImportant = fileScanner.isImportantFile(restoredFile.name, restoredFile.absolutePath),
                            indexedEpochMs = System.currentTimeMillis()
                        )
                    )
                    val realId = fileMetadataDao.getByPath(restoredFile.absolutePath)?.id ?: insertedId
                    if (realId != 0L) {
                        searchDao.batchIndexFilenames(listOf(realId to restoredFile.name))
                    }
                }
            }
        }

        if (restoredCount > 0) {
            actionLogDao.markActionUndone(lastLog.actionId)
            notifyMutated()
        }

        return ActionResult(
            actionId = lastLog.actionId,
            success = restoredCount > 0,
            affectedFilesCount = restoredCount,
            reclaimedBytes = restoredBytes,
            message = "Undone! Restored $restoredCount file(s) (${formatBytes(restoredBytes)})",
            undoAvailable = false
        )
    }

    suspend fun purgeExpiredTrashIfNeeded(): Int {
        val removedPaths = safeFileOps.purgeExpiredTrash()
        for (path in removedPaths) {
            actionLogDao.deleteByTrashPath(path)
        }
        if (removedPaths.isNotEmpty()) notifyMutated()
        return removedPaths.size
    }

    override suspend fun getRecentActions(limit: Int): List<ActionProposal> {
        val logs = actionLogDao.getRecentActions(limit)
        val grouped = logs.groupBy { it.actionId }

        return grouped.map { (actionId, actionLogs) ->
            val first = actionLogs.first()
            val totalSize = actionLogs.sumOf { it.fileSize }
            ActionProposal(
                actionId = actionId,
                actionType = try { ActionType.valueOf(first.actionType) } catch (e: Exception) { ActionType.MOVE_TO_TRASH },
                description = "Moved ${actionLogs.size} files to trash",
                targetFiles = emptyList(),
                totalSizeBytes = totalSize,
                timestampEpochMs = first.timestampEpochMs
            )
        }
    }

    private fun formatBytes(bytes: Long): String {
        val kb = bytes / 1024.0
        val mb = kb / 1024.0
        val gb = mb / 1024.0
        return when {
            gb >= 1.0 -> String.format("%.2f GB", gb)
            mb >= 1.0 -> String.format("%.1f MB", mb)
            kb >= 1.0 -> String.format("%.1f KB", kb)
            else -> "$bytes B"
        }
    }
}
