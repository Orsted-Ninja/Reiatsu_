package com.storagesense.app.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.storagesense.app.action.ActionEngine
import com.storagesense.app.action.SafeFileOps
import com.storagesense.app.ai.embedding.TextEmbeddingModel
import com.storagesense.app.ai.llm.OnDeviceLlmEngine
import com.storagesense.app.data.local.room.ActionLogDao
import com.storagesense.app.domain.repository.FileRepository
import com.storagesense.app.indexing.IndexProgress
import com.storagesense.app.indexing.StorageIndexManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

import com.storagesense.app.indexing.FolderConfigManager
import com.storagesense.app.indexing.IndexedFolder
import com.storagesense.app.data.local.room.SearchDao

data class SettingsUiState(
    val trashCount: Int = 0,
    val trashSizeFormatted: String = "0 B",
    val totalFilesIndexed: Int = 0,
    val indexProgress: IndexProgress = IndexProgress(),
    val isNeuralModelActive: Boolean = false,
    val onDeviceLlmName: String? = null,
    val isOnDeviceLlmReady: Boolean = false,
    val useGemmaLlm: Boolean = false,
    val deviceRamGb: Float = 0f,
    val llmModelStatus: String = "Lite Mode (~200 MB RAM)",
    val actionMessage: String? = null,
    val folders: List<IndexedFolder> = emptyList(),
    val suggestedFolders: List<String> = emptyList()
)

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val safeFileOps: SafeFileOps,
    private val actionEngine: ActionEngine,
    private val actionLogDao: ActionLogDao,
    private val storageIndexManager: StorageIndexManager,
    private val fileRepository: FileRepository,
    private val textEmbeddingModel: TextEmbeddingModel,
    private val onDeviceLlmEngine: OnDeviceLlmEngine,
    private val folderConfigManager: FolderConfigManager,
    private val searchDao: SearchDao
) : ViewModel() {

    private val _uiState = MutableStateFlow(SettingsUiState())
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

    init {
        refreshStats()
        viewModelScope.launch {
            folderConfigManager.folders.collect { list ->
                val suggested = withContext(Dispatchers.IO) { folderConfigManager.getSuggestedFolders() }
                _uiState.update {
                    it.copy(folders = list, suggestedFolders = suggested)
                }
            }
        }
        viewModelScope.launch {
            textEmbeddingModel.loadModel()
            val (isReady, name, gemmaEnabled, ramGb) = withContext(Dispatchers.IO) {
                Quadruple(
                    onDeviceLlmEngine.isModelAvailable(),
                    onDeviceLlmEngine.getDetectedModelName(),
                    onDeviceLlmEngine.isGemmaEnabledByUser(),
                    onDeviceLlmEngine.getDeviceTotalRamGb()
                )
            }
            _uiState.update {
                it.copy(
                    isNeuralModelActive = textEmbeddingModel.isNeuralOnnxActive,
                    isOnDeviceLlmReady = isReady,
                    onDeviceLlmName = name,
                    useGemmaLlm = gemmaEnabled,
                    deviceRamGb = ramGb,
                    llmModelStatus = formatLlmStatus(gemmaEnabled, isReady, name)
                )
            }
        }
        viewModelScope.launch {
            storageIndexManager.progress.collect { prog ->
                _uiState.update { it.copy(indexProgress = prog) }
                if (!prog.isRunning) {
                    refreshStats()
                }
            }
        }
        viewModelScope.launch {
            actionEngine.actionEvents.collect {
                refreshStats()
            }
        }
    }

    private data class Quadruple<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    fun refreshStats() {
        viewModelScope.launch {
            val stats = withContext(Dispatchers.IO) {
                val (count, bytes) = safeFileOps.getTrashStats()
                val totalFiles = fileRepository.getTotalIndexedCount()
                val modelName = onDeviceLlmEngine.getDetectedModelName()
                val isModelReady = onDeviceLlmEngine.isModelAvailable()
                val gemmaEnabled = onDeviceLlmEngine.isGemmaEnabledByUser()
                val ramGb = onDeviceLlmEngine.getDeviceTotalRamGb()
                listOf(count, bytes, totalFiles, modelName, isModelReady, gemmaEnabled, ramGb)
            }
            val count = stats[0] as Int
            val bytes = stats[1] as Long
            val totalFiles = stats[2] as Int
            val modelName = stats[3] as String?
            val isModelReady = stats[4] as Boolean
            val gemmaEnabled = stats[5] as Boolean
            val ramGb = stats[6] as Float
            _uiState.update {
                it.copy(
                    trashCount = count,
                    trashSizeFormatted = formatBytes(bytes),
                    totalFilesIndexed = totalFiles,
                    onDeviceLlmName = modelName,
                    isOnDeviceLlmReady = isModelReady,
                    useGemmaLlm = gemmaEnabled,
                    deviceRamGb = ramGb,
                    llmModelStatus = formatLlmStatus(gemmaEnabled, isModelReady, modelName)
                )
            }
        }
    }

    fun toggleGemmaLlm(enabled: Boolean) {
        viewModelScope.launch {
            val (modelName, isReady) = withContext(Dispatchers.IO) {
                onDeviceLlmEngine.setGemmaEnabledByUser(enabled)
                Pair(onDeviceLlmEngine.getDetectedModelName(), onDeviceLlmEngine.isModelAvailable())
            }
            _uiState.update {
                it.copy(
                    useGemmaLlm = enabled,
                    onDeviceLlmName = modelName,
                    isOnDeviceLlmReady = isReady,
                    llmModelStatus = formatLlmStatus(enabled, isReady, modelName),
                    actionMessage = if (enabled) {
                        if (isReady) "Gemma LLM enabled (auto-unloads after 60s idle)" else "Gemma LLM enabled — copy weights to /sdcard/StorageSense/models/"
                    } else {
                        "Switched to Lite Neural Mode (~200 MB RAM, Gemma unloaded)"
                    }
                )
            }
        }
    }

    private fun formatLlmStatus(gemmaEnabled: Boolean, isModelReady: Boolean, name: String?): String {
        return when {
            !gemmaEnabled -> "Lite Mode Active (MiniLM MMR • Low RAM)"
            isModelReady -> "Gemma Enabled: $name (60s idle unload)"
            else -> "Gemma Enabled (No model in /sdcard/StorageSense/models)"
        }
    }

    fun emptyTrash() {
        viewModelScope.launch {
            val deleted = withContext(Dispatchers.IO) {
                val count = safeFileOps.emptyTrash()
                actionLogDao.markAllTrashEmptied()
                count
            }
            actionEngine.notifyMutated()
            refreshStats()
            _uiState.update { it.copy(actionMessage = "Trash cleared ($deleted files removed)") }
        }
    }

    fun triggerRescan() {
        storageIndexManager.startScan(force = true)
    }

    fun toggleFolder(folder: IndexedFolder, isEnabled: Boolean) {
        viewModelScope.launch {
            folderConfigManager.toggleFolder(folder.id, isEnabled)
            if (!isEnabled) {
                fileRepository.deleteByPathPrefix(folder.path)
                searchDao.cleanupOrphanFts()
                refreshStats()
                _uiState.value = _uiState.value.copy(
                    actionMessage = "Disabled ${folder.displayName} (Index updated)"
                )
            } else {
                _uiState.value = _uiState.value.copy(
                    actionMessage = "Enabled ${folder.displayName}. Tap 'Re-scan Storage' to index."
                )
            }
        }
    }

    fun addCustomFolder(path: String, customName: String = "") {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                folderConfigManager.addCustomFolder(path, customName)
            }
            if (result.isSuccess) {
                val folder = result.getOrThrow()
                _uiState.update {
                    it.copy(actionMessage = "Added ${folder.displayName}. Tap 'Re-scan Storage' to index.")
                }
            } else {
                val msg = result.exceptionOrNull()?.message ?: "Failed to add folder"
                _uiState.update { it.copy(actionMessage = msg) }
            }
        }
    }

    fun removeCustomFolder(folder: IndexedFolder) {
        viewModelScope.launch {
            folderConfigManager.removeCustomFolder(folder.id)
            fileRepository.deleteByPathPrefix(folder.path)
            searchDao.cleanupOrphanFts()
            refreshStats()
            _uiState.value = _uiState.value.copy(
                actionMessage = "Removed ${folder.displayName} from index"
            )
        }
    }

    fun clearActionMessage() {
        _uiState.value = _uiState.value.copy(actionMessage = null)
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
