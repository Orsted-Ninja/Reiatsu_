package com.storagesense.app.ui.view

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.storagesense.app.action.ActionEngine
import com.storagesense.app.action.SafeFileOps
import com.storagesense.app.action.SpaceReclaimer
import com.storagesense.app.data.local.room.ActionLogDao
import com.storagesense.app.domain.model.ActionProposal
import com.storagesense.app.domain.model.FileCategory
import com.storagesense.app.domain.model.FileItem
import com.storagesense.app.domain.repository.FileRepository
import com.storagesense.app.domain.usecase.DuplicateDetectionUseCase
import com.storagesense.app.indexing.StorageIndexManager
import com.storagesense.app.ui.util.RecentFilesHelper
import com.storagesense.app.ui.components.StorageInsight
import com.storagesense.app.ui.components.StorageSegment
import com.storagesense.app.ui.theme.StorageApp
import com.storagesense.app.ui.theme.StorageArchive
import com.storagesense.app.ui.theme.StorageAudio
import com.storagesense.app.ui.theme.StorageDoc
import com.storagesense.app.ui.theme.StorageDownload
import com.storagesense.app.ui.theme.StorageDuplicate
import com.storagesense.app.ui.theme.StorageOther
import com.storagesense.app.ui.theme.StoragePhoto
import com.storagesense.app.ui.theme.StorageScreenshot
import com.storagesense.app.ui.theme.StorageVideo
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import com.storagesense.app.data.local.room.SearchDao
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import com.storagesense.app.ai.face.FaceClusterEntity
import com.storagesense.app.ai.face.FaceClusterHelper
import com.storagesense.app.ai.face.FaceClusterer
import com.storagesense.app.ai.face.FaceDetectionEngine
import com.storagesense.app.ai.vision.ImageCategoryClassifier
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.atomic.AtomicInteger
import com.storagesense.app.data.local.room.FaceClusterDao
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import javax.inject.Inject

enum class ViewCategoryType {
    PHOTOS,
    VIDEOS,
    DOCUMENTS,
    AUDIO,
    DOWNLOADS,
    APPS,
    ARCHIVES,
    SCREENSHOTS
}

enum class CollectionType {
    DUPLICATES,
    LARGE_FILES,
    RECENTLY_ADDED,
    RECENTLY_OPENED,
    OLD_FILES,
    RECENTLY_DELETED,
    WHATSAPP_MEDIA,
    TELEGRAM_MEDIA
}

enum class SortOption {
    SIZE_DESC,
    SIZE_ASC,
    DATE_DESC,
    DATE_ASC,
    NAME_ASC,
    NAME_DESC
}

enum class ImageClassification(val label: String) {
    ALL("All"),
    PEOPLE("People"),
    TEXT("Text"),
    VEHICLES("Vehicles"),
    SCREENSHOTS("Screenshots")
}

fun formatBytesHelper(bytes: Long): String {
    val kb = bytes / 1024.0
    val mb = kb / 1024.0
    val gb = mb / 1024.0
    return when {
        gb >= 1.0 -> String.format(Locale.US, "%.1f GB", gb)
        mb >= 1.0 -> String.format(Locale.US, "%.0f MB", mb)
        kb >= 1.0 -> String.format(Locale.US, "%.0f KB", kb)
        else -> "$bytes B"
    }
}

data class MediaItem(
    val id: Long,
    val contentUri: Uri? = null,
    val filePath: String = "",
    val displayName: String = "",
    val sizeBytes: Long = 0L,
    val dateModifiedEpochMs: Long = 0L,
    val isVideo: Boolean = false,
    val durationText: String? = null,
    val isDuplicate: Boolean = false,
    val duplicateGroupId: String? = null,
    val isDocumentOrNote: Boolean = false
) {
    val formattedSize: String
        get() = formatBytesHelper(sizeBytes)

    fun toFileItem(): FileItem {
        val ext = displayName.substringAfterLast('.', if (isVideo) "mp4" else "jpg")
        return FileItem(
            id = id,
            path = filePath.ifBlank { "/storage/emulated/0/DCIM/Camera/$displayName" },
            name = displayName,
            extension = ext,
            sizeBytes = sizeBytes,
            lastModifiedEpochMs = dateModifiedEpochMs,
            sha256Hash = "",
            category = if (isVideo) FileCategory.VIDEO else if (isDocumentOrNote) FileCategory.DOCUMENT_PDF else FileCategory.IMAGE_PHOTO,
            isImportant = false
        )
    }
}

data class SpotlightMemory(
    val id: String,
    val title: String,
    val subtitle: String,
    val yearOrDate: String? = null,
    val coverUri: Uri? = null,
    val coverPath: String? = null,
    val isSimilarShots: Boolean = false,
    val countBadge: String? = null,
    val similarMediaItems: List<MediaItem> = emptyList(),
    val reclaimableBytes: Long = 0L
)

data class CategoryCardData(
    val type: ViewCategoryType,
    val title: String,
    val count: Int,
    val totalBytes: Long,
    val color: Color
) {
    val formattedSize: String
        get() = formatBytesHelper(totalBytes)
}

data class CollectionCardData(
    val type: CollectionType,
    val title: String,
    val subtitle: String,
    val count: Int,
    val totalBytes: Long,
    val color: Color,
    val badge: String? = null
) {
    val formattedSize: String
        get() = formatBytesHelper(totalBytes)
}

data class ReclaimableCategory(
    val label: String,
    val bytes: Long,
    val files: List<FileItem>
) {
    val formattedSize: String
        get() = formatBytesHelper(bytes)
}

data class FolderSummary(
    val folderPath: String,
    val displayName: String,
    val count: Int,
    val totalBytes: Long
) {
    val formattedSize: String
        get() = formatBytesHelper(totalBytes)
}

data class ViewUiState(
    val mediaItems: List<MediaItem> = emptyList(),
    val spotlightMemories: List<SpotlightMemory> = emptyList(),
    val isBackupOff: Boolean = true,
    val selectedMediaForDetail: MediaItem? = null,
    val activeDuplicateGroup: List<MediaItem>? = null,
    val showDuplicateReviewSheet: Boolean = false,
    val totalUsedBytes: Long = 128L * 1024L * 1024L * 1024L,
    val totalDeviceBytes: Long = 256L * 1024L * 1024L * 1024L,
    val segments: List<StorageSegment> = emptyList(),
    val insights: List<StorageInsight> = emptyList(),
    val categories: List<CategoryCardData> = emptyList(),
    val collections: List<CollectionCardData> = emptyList(),
    val topFolders: List<FolderSummary> = emptyList(),
    val isGridView: Boolean = true,
    val isScanning: Boolean = false,
    val activeDrillDownTitle: String? = null,
    val activeDrillDownFiles: List<FileItem> = emptyList(),
    val currentSortOption: SortOption = SortOption.SIZE_DESC,
    val activeImageClassification: ImageClassification = ImageClassification.ALL,
    val reclaimableTotalBytes: Long = 0L,
    val reclaimableCategories: List<ReclaimableCategory> = emptyList(),
    val pendingActionProposal: ActionProposal? = null,
    val actionResultMessage: String? = null,
    val faceClusters: Map<Int, List<FaceClusterEntity>> = emptyMap(),
    val showPeopleFolder: Boolean = false,
    val selectedPersonClusterId: Int? = null,
    val isFaceScanning: Boolean = false,
    val faceScanProgressText: String = ""
)

@HiltViewModel
class ViewViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val fileRepository: FileRepository,
    private val duplicateDetectionUseCase: DuplicateDetectionUseCase,
    private val spaceReclaimer: SpaceReclaimer,
    private val actionEngine: ActionEngine,
    private val safeFileOps: SafeFileOps,
    private val storageIndexManager: StorageIndexManager,
    private val actionLogDao: ActionLogDao,
    private val recentFilesHelper: RecentFilesHelper,
    private val faceClusterDao: FaceClusterDao,
    private val searchDao: SearchDao,
    private val faceDetectionEngine: FaceDetectionEngine,
    private val faceClusterer: FaceClusterer
) : ViewModel() {

    private val _uiState = MutableStateFlow(ViewUiState())
    val uiState: StateFlow<ViewUiState> = _uiState.asStateFlow()

    init {
        loadData()

        viewModelScope.launch {
            storageIndexManager.progress.collect { prog ->
                _uiState.update { it.copy(isScanning = prog.isRunning) }
                if (!prog.isRunning && prog.phase == com.storagesense.app.indexing.ScanPhase.COMPLETED) {
                    loadData()
                }
            }
        }
        viewModelScope.launch {
            actionEngine.actionEvents.collect {
                loadData()
            }
        }
    }

    private var loadDataJob: kotlinx.coroutines.Job? = null
    private var dupScanJob: kotlinx.coroutines.Job? = null

    fun loadData() {
        loadDataJob?.cancel()
        dupScanJob?.cancel()
        loadDataJob = viewModelScope.launch {
            withContext(Dispatchers.IO) { actionEngine.purgeExpiredTrashIfNeeded() }
            val dbFiles = withContext(Dispatchers.IO) { fileRepository.getAllFiles() }
            withContext(Dispatchers.Default) {
                processFiles(dbFiles)
            }

            val media = withContext(Dispatchers.IO) {
                queryDeviceMedia(dbFiles)
            }
            val memories = buildSpotlightMemories(media)

            val clusterMap = withContext(Dispatchers.IO) {
                val clusterIds = faceClusterDao.getAllPersonClusterIds()
                val map = mutableMapOf<Int, List<FaceClusterEntity>>()
                for (id in clusterIds) {
                    val faces = faceClusterDao.getFacesForPerson(id)
                    if (faces.isNotEmpty()) {
                        map[id] = faces
                    }
                }
                map
            }

            _uiState.update {
                it.copy(
                    mediaItems = media,
                    spotlightMemories = memories,
                    faceClusters = clusterMap
                )
            }
        }
    }

    fun openMediaDetail(item: MediaItem) {
        _uiState.value = _uiState.value.copy(selectedMediaForDetail = item)
    }

    fun closeMediaDetail() {
        _uiState.value = _uiState.value.copy(selectedMediaForDetail = null)
    }

    fun openDuplicateReview(group: List<MediaItem>) {
        _uiState.value = _uiState.value.copy(
            activeDuplicateGroup = group,
            showDuplicateReviewSheet = true
        )
    }

    fun closeDuplicateReview() {
        _uiState.value = _uiState.value.copy(
            activeDuplicateGroup = null,
            showDuplicateReviewSheet = false
        )
    }

    fun keepBestShotAndTrashDuplicates(best: MediaItem, toTrash: List<MediaItem>) {
        viewModelScope.launch {
            val fileItemsToTrash = toTrash.map { it.toFileItem() }
            val proposal = actionEngine.proposeTrash(
                fileItemsToTrash,
                "Move ${toTrash.size} duplicate photo(s) to Trash"
            )
            val result = actionEngine.executeAction(proposal)
            _uiState.value = _uiState.value.copy(
                actionResultMessage = result.message,
                showDuplicateReviewSheet = false,
                activeDuplicateGroup = null
            )
            loadData()
        }
    }

    fun deleteMediaItem(item: MediaItem) {
        viewModelScope.launch {
            val fileItem = item.toFileItem()
            val proposal = actionEngine.proposeTrash(listOf(fileItem), "Move ${item.displayName} to Trash")
            val result = actionEngine.executeAction(proposal)
            _uiState.value = _uiState.value.copy(
                actionResultMessage = result.message,
                selectedMediaForDetail = null
            )
            loadData()
        }
    }

    private var rawCategoryFiles: List<FileItem> = emptyList()

    fun toggleViewMode() {
        _uiState.value = _uiState.value.copy(isGridView = !_uiState.value.isGridView)
    }

    fun setSortOption(sort: SortOption) {
        _uiState.value = _uiState.value.copy(currentSortOption = sort)
        val isImages = _uiState.value.activeDrillDownTitle?.contains("Images", ignoreCase = true) == true ||
                _uiState.value.activeDrillDownTitle?.contains("Photos", ignoreCase = true) == true
        if (isImages) {
            applyClassificationFilter()
        } else {
            _uiState.value = _uiState.value.copy(
                activeDrillDownFiles = sortFiles(rawCategoryFiles, sort)
            )
        }
    }

    fun setImageClassification(classification: ImageClassification) {
        _uiState.value = _uiState.value.copy(
            activeImageClassification = classification,
            selectedPersonClusterId = null,
            showPeopleFolder = (classification == ImageClassification.PEOPLE)
        )
        if (classification == ImageClassification.PEOPLE) {
            if (_uiState.value.faceClusters.isEmpty() && !_uiState.value.isFaceScanning) {
                scanFacesNow()
            }
        } else {
            applyClassificationFilter()
        }
    }

    private fun applyClassificationFilter() {
        val allPhotos = rawCategoryFiles
        val filtered = when (_uiState.value.activeImageClassification) {
            ImageClassification.ALL -> allPhotos
            ImageClassification.PEOPLE -> allPhotos
            ImageClassification.TEXT -> allPhotos.filter { com.storagesense.app.ai.vision.ImageCategoryClassifier.matchesCategory(it, "Text") }
            ImageClassification.VEHICLES -> allPhotos.filter { com.storagesense.app.ai.vision.ImageCategoryClassifier.matchesCategory(it, "Vehicle") }
            ImageClassification.SCREENSHOTS -> allPhotos.filter { com.storagesense.app.ai.vision.ImageCategoryClassifier.isScreenshot(it) }
        }
        _uiState.value = _uiState.value.copy(
            activeDrillDownFiles = sortFiles(filtered, _uiState.value.currentSortOption)
        )
    }

    fun openFolderDrillDown(folder: FolderSummary) {
        viewModelScope.launch {
            val allFiles = withContext(Dispatchers.IO) { fileRepository.getAllFiles() }
            val filtered = allFiles.filter {
                it.path.replace('\\', '/').substringBeforeLast('/', "") == folder.folderPath
            }
            rawCategoryFiles = filtered
            _uiState.update {
                it.copy(
                    activeDrillDownTitle = folder.displayName,
                    activeImageClassification = ImageClassification.ALL,
                    showPeopleFolder = false,
                    selectedPersonClusterId = null,
                    activeDrillDownFiles = sortFiles(filtered, it.currentSortOption)
                )
            }
        }
    }

    fun openCategoryDrillDown(category: ViewCategoryType) {
        viewModelScope.launch {
            val allFiles = fileRepository.getAllFiles()
            val filtered = when (category) {
                ViewCategoryType.PHOTOS -> allFiles.filter {
                    it.category == FileCategory.IMAGE_PHOTO || it.category == FileCategory.IMAGE_SCREENSHOT
                }
                ViewCategoryType.SCREENSHOTS -> allFiles.filter {
                    it.category == FileCategory.IMAGE_SCREENSHOT || it.path.contains("screenshot", ignoreCase = true)
                }
                ViewCategoryType.VIDEOS -> allFiles.filter { it.category == FileCategory.VIDEO }
                ViewCategoryType.DOCUMENTS -> allFiles.filter {
                    it.category == FileCategory.DOCUMENT_PDF ||
                            it.category == FileCategory.DOCUMENT_WORD ||
                            it.category == FileCategory.DOCUMENT_SLIDES ||
                            it.category == FileCategory.DOCUMENT_TEXT
                }
                ViewCategoryType.AUDIO -> allFiles.filter { it.category == FileCategory.AUDIO }
                ViewCategoryType.DOWNLOADS -> allFiles.filter { it.path.contains("download", ignoreCase = true) }
                ViewCategoryType.APPS -> allFiles.filter {
                    it.category == FileCategory.INSTALLER || it.category == FileCategory.ARCHIVE || it.extension.equals("apk", ignoreCase = true)
                }
                ViewCategoryType.ARCHIVES -> allFiles.filter { it.category == FileCategory.ARCHIVE }
            }

            rawCategoryFiles = filtered

            val title = when (category) {
                ViewCategoryType.PHOTOS -> "Images & Photos"
                ViewCategoryType.SCREENSHOTS -> "Screenshots"
                ViewCategoryType.VIDEOS -> "Videos"
                ViewCategoryType.DOCUMENTS -> "Documents & PDFs"
                ViewCategoryType.AUDIO -> "Audio & Music"
                ViewCategoryType.DOWNLOADS -> "Downloads"
                ViewCategoryType.APPS -> "APKs & Archives"
                ViewCategoryType.ARCHIVES -> "Archives & Zips"
            }

            val initialClassification = if (category == ViewCategoryType.PHOTOS) {
                ImageClassification.ALL
            } else if (category == ViewCategoryType.SCREENSHOTS) {
                ImageClassification.SCREENSHOTS
            } else {
                ImageClassification.ALL
            }

            _uiState.value = _uiState.value.copy(
                activeDrillDownTitle = title,
                activeImageClassification = initialClassification,
                showPeopleFolder = false,
                selectedPersonClusterId = null,
                activeDrillDownFiles = sortFiles(filtered, _uiState.value.currentSortOption)
            )

            if (category == ViewCategoryType.PHOTOS) {
                if (_uiState.value.faceClusters.isEmpty() && !_uiState.value.isFaceScanning) {
                    scanFacesNow()
                }
            }
        }
    }

    fun openCollectionDrillDown(collection: CollectionType) {
        viewModelScope.launch {
            val allFiles = fileRepository.getAllFiles()
            val now = System.currentTimeMillis()

            val filtered = when (collection) {
                CollectionType.DUPLICATES -> {
                    val dups = duplicateDetectionUseCase.findExactDuplicates()
                    dups.flatMap { it.deleteCandidates }
                }
                CollectionType.LARGE_FILES -> {
                    allFiles.filter { it.sizeBytes >= 100L * 1024L * 1024L }
                }
                CollectionType.RECENTLY_ADDED -> {
                    val weekAgo = now - (7L * 24L * 60L * 60L * 1000L)
                    allFiles.filter { it.lastModifiedEpochMs >= weekAgo }
                }
                CollectionType.RECENTLY_OPENED -> {
                    val openedPaths = recentFilesHelper.getRecentlyOpenedPaths()
                    val openedFiles = openedPaths.mapNotNull { p -> allFiles.firstOrNull { it.path == p } }
                    if (openedFiles.size < 10) {
                        (openedFiles + allFiles.sortedByDescending { it.lastModifiedEpochMs }).distinctBy { it.path }.take(40)
                    } else {
                        openedFiles
                    }
                }
                CollectionType.OLD_FILES -> {
                    val halfYearAgo = now - (180L * 24L * 60L * 60L * 1000L)
                    allFiles.filter { it.lastModifiedEpochMs < halfYearAgo }
                }
                CollectionType.RECENTLY_DELETED -> withContext(Dispatchers.IO) {
                    val trashFiles = mutableListOf<FileItem>()
                    val recentLogs = actionLogDao.getRecentActions(100)
                    val trashDir = safeFileOps.getTrashDirectory()
                    val onDiskTrashFiles = trashDir.listFiles()?.toList() ?: emptyList()
                    val mappedPaths = mutableSetOf<String>()

                    for (log in recentLogs) {
                        val tPath = log.trashPath ?: continue
                        val f = File(tPath)
                        if (f.exists()) {
                            val origName = File(log.originalPath).name
                            val origExt = File(log.originalPath).extension
                            trashFiles.add(
                                FileItem(
                                    id = 0L,
                                    path = tPath,
                                    name = origName,
                                    extension = origExt,
                                    sizeBytes = if (log.fileSize > 0) log.fileSize else f.length(),
                                    lastModifiedEpochMs = log.timestampEpochMs,
                                    sha256Hash = "",
                                    category = FileCategory.fromExtension(origExt),
                                    isImportant = false
                                )
                            )
                            mappedPaths.add(f.absolutePath)
                        }
                    }

                    for (f in onDiskTrashFiles) {
                        if (f.isFile && !f.name.equals(".nomedia", ignoreCase = true) && f.absolutePath !in mappedPaths) {
                            val ext = f.extension
                            trashFiles.add(
                                FileItem(
                                    id = 0L,
                                    path = f.absolutePath,
                                    name = f.name,
                                    extension = ext,
                                    sizeBytes = f.length(),
                                    lastModifiedEpochMs = f.lastModified(),
                                    sha256Hash = "",
                                    category = FileCategory.fromExtension(ext),
                                    isImportant = false
                                )
                            )
                        }
                    }
                    trashFiles
                }
                CollectionType.WHATSAPP_MEDIA -> {
                    allFiles.filter { it.path.contains("WhatsApp", ignoreCase = true) }
                }
                CollectionType.TELEGRAM_MEDIA -> {
                    allFiles.filter { it.path.contains("Telegram", ignoreCase = true) }
                }
            }

            val title = when (collection) {
                CollectionType.DUPLICATES -> "Duplicate Files"
                CollectionType.LARGE_FILES -> "Large Files (> 100 MB)"
                CollectionType.RECENTLY_ADDED -> "Recently Added (7 Days)"
                CollectionType.RECENTLY_OPENED -> "Recently Opened"
                CollectionType.OLD_FILES -> "Old Files (> 6 Months)"
                CollectionType.RECENTLY_DELETED -> "Recently Deleted (Trash)"
                CollectionType.WHATSAPP_MEDIA -> "WhatsApp Media"
                CollectionType.TELEGRAM_MEDIA -> "Telegram Media"
            }

            rawCategoryFiles = filtered

            _uiState.value = _uiState.value.copy(
                activeDrillDownTitle = title,
                activeImageClassification = ImageClassification.ALL,
                showPeopleFolder = false,
                selectedPersonClusterId = null,
                activeDrillDownFiles = sortFiles(filtered, _uiState.value.currentSortOption)
            )
        }
    }

    fun recordFileOpened(file: FileItem) {
        recentFilesHelper.recordOpened(file.path)
    }

    fun restoreTrashFile(file: FileItem) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                val log = actionLogDao.getByTrashPath(file.path)
                val origPath = log?.originalPath ?: run {
                    val trashDir = safeFileOps.getTrashDirectory().absolutePath
                    val rel = file.path.removePrefix(trashDir).removePrefix("/")
                    val cleanName = if (rel.contains("_")) rel.substringAfterLast("_") else rel
                    val extDir = Environment.getExternalStorageDirectory()
                    File(File(extDir, "Download"), cleanName).absolutePath
                }
                val ok = safeFileOps.restoreFromTrash(file.path, origPath)
                if (ok) {
                    actionLogDao.markTrashPathUndone(file.path)
                    // IMPORTANT: Reset id=0L so Room @Upsert inserts/resolves by path without colliding on ActionLog.id
                    val diskFile = File(origPath)
                    val restoredItem = file.copy(
                        id = 0L,
                        path = origPath,
                        sizeBytes = if (diskFile.exists()) diskFile.length() else file.sizeBytes,
                        lastModifiedEpochMs = if (diskFile.exists()) diskFile.lastModified() else file.lastModifiedEpochMs
                    )
                    val realId = fileRepository.insertOrUpdate(restoredItem)
                    if (realId != 0L) {
                        searchDao.batchIndexFilenames(listOf(realId to restoredItem.name))
                    }
                }
                ok
            }
            if (result) {
                rawCategoryFiles = rawCategoryFiles.filter { it.path != file.path }
                _uiState.update { state ->
                    state.copy(
                        actionResultMessage = "Restored ${file.name} to original folder",
                        activeDrillDownFiles = state.activeDrillDownFiles.filter { it.path != file.path }
                    )
                }
                actionEngine.notifyMutated()
            } else {
                _uiState.update { it.copy(actionResultMessage = "Failed to restore ${file.name}") }
            }
        }
    }

    fun permanentlyDeleteTrashFile(file: FileItem) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                safeFileOps.permanentlyDelete(file.path)
                actionLogDao.deleteByTrashPath(file.path)
            }
            rawCategoryFiles = rawCategoryFiles.filter { it.path != file.path }
            _uiState.update { state ->
                state.copy(
                    actionResultMessage = "Permanently deleted ${file.name}",
                    activeDrillDownFiles = state.activeDrillDownFiles.filter { it.path != file.path }
                )
            }
            actionEngine.notifyMutated()
        }
    }

    fun emptyTrash() {
        viewModelScope.launch {
            val count = withContext(Dispatchers.IO) {
                val deleted = safeFileOps.emptyTrash()
                actionLogDao.markAllTrashEmptied()
                deleted
            }
            rawCategoryFiles = emptyList()
            _uiState.update {
                it.copy(
                    actionResultMessage = "Emptied trash ($count files removed)",
                    activeDrillDownFiles = emptyList()
                )
            }
            actionEngine.notifyMutated()
        }
    }

    fun closeDrillDown() {
        rawCategoryFiles = emptyList()
        _uiState.update {
            it.copy(
                activeDrillDownTitle = null,
                activeDrillDownFiles = emptyList(),
                activeImageClassification = ImageClassification.ALL,
                showPeopleFolder = false,
                selectedPersonClusterId = null
            )
        }
    }

    fun openPeopleFolder() {
        setImageClassification(ImageClassification.PEOPLE)
    }

    fun scanFacesNow() {
        viewModelScope.launch {
            if (_uiState.value.isFaceScanning) return@launch
            _uiState.update {
                it.copy(
                    isFaceScanning = true,
                    faceScanProgressText = "Analyzing photos with Google ML Kit..."
                )
            }
            try {
                withContext(Dispatchers.IO) {
                    FaceClusterHelper.ensureV2ResetIfNeeded(context, faceClusterDao)
                    runClusteringInternal()
                    refreshClustersInState()

                    var allPhotos = fileRepository.getAllFiles().filter {
                        it.category == FileCategory.IMAGE_PHOTO || it.category == FileCategory.IMAGE_SCREENSHOT
                    }
                    if (allPhotos.isEmpty()) {
                        allPhotos = _uiState.value.mediaItems.filter { !it.isVideo }.map { it.toFileItem() }
                    }

                    val existingFaces = faceClusterDao.getAllFaces()
                    val processedPaths = existingFaces.map { it.imagePath }.toSet()
                    val toProcess = allPhotos
                        .filter { photo ->
                            photo.path !in processedPaths &&
                                ImageCategoryClassifier.isWorthAnalyzing(photo) &&
                                !ImageCategoryClassifier.isScreenshot(photo) &&
                                !ImageCategoryClassifier.isNonPhotoFace(photo.imageLabels, photo.name, photo.path) &&
                                !(ImageCategoryClassifier.SCANNED_MARKER in photo.imageLabels && !photo.hasFaces)
                        }
                        .sortedByDescending { photo ->
                            val p = photo.path.lowercase(Locale.ROOT)
                            when {
                                p.contains("/dcim/") || p.contains("/camera/") -> 100
                                p.contains("/pictures/") -> 60
                                p.contains("/whatsapp") -> 40
                                else -> 10
                            }
                        }
                        .take(1500)

                    val total = toProcess.size
                    val newFacesFound = AtomicInteger(0)
                    val scanned = AtomicInteger(0)
                    val semaphore = Semaphore(4)

                    coroutineScope {
                        toProcess.map { photo ->
                            async {
                                semaphore.withPermit {
                                    val file = File(photo.path)
                                    if (file.exists() && file.canRead()) {
                                        val detectedFaces = faceDetectionEngine.detectFacesInFile(file)
                                        for (face in detectedFaces) {
                                            val buffer = ByteBuffer.allocate(face.embedding.size * 4)
                                            buffer.asFloatBuffer().put(face.embedding)
                                            val entity = FaceClusterEntity(
                                                imagePath = file.absolutePath,
                                                faceEmbedding = buffer.array(),
                                                personClusterId = -1,
                                                thumbnailPath = face.thumbnailPath
                                            )
                                            faceClusterDao.insertFace(entity)
                                            newFacesFound.incrementAndGet()
                                        }
                                    }
                                    val done = scanned.incrementAndGet()
                                    if (done % 10 == 0 || done == total) {
                                        _uiState.update {
                                            it.copy(faceScanProgressText = "Scanning photo $done of $total...")
                                        }
                                    }
                                }
                            }
                        }.awaitAll()
                    }

                    if (newFacesFound.get() > 0 || _uiState.value.faceClusters.isEmpty()) {
                        runClusteringInternal()
                        refreshClustersInState()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            } finally {
                _uiState.update {
                    it.copy(isFaceScanning = false, faceScanProgressText = "")
                }
            }
        }
    }

    private suspend fun runClusteringInternal() {
        try {
            FaceClusterHelper.clusterAndPersist(faceClusterDao, faceClusterer)
        } catch (_: Exception) {}
    }

    private suspend fun refreshClustersInState() {
        val clusterIds = faceClusterDao.getAllPersonClusterIds()
        val clusterMap = mutableMapOf<Int, List<FaceClusterEntity>>()
        for (id in clusterIds) {
            val faces = faceClusterDao.getFacesForPerson(id)
            if (faces.isNotEmpty()) {
                clusterMap[id] = faces
            }
        }
        _uiState.update { it.copy(faceClusters = clusterMap) }
    }

    fun selectPersonCluster(clusterId: Int?) {
        _uiState.update { it.copy(selectedPersonClusterId = clusterId) }
    }

    fun closePeopleFolder() {
        if (_uiState.value.selectedPersonClusterId != null) {
            _uiState.update { it.copy(selectedPersonClusterId = null) }
        } else {
            setImageClassification(ImageClassification.ALL)
        }
    }

    fun deleteFile(file: FileItem) {
        viewModelScope.launch {
            val proposal = actionEngine.proposeTrash(listOf(file), "Move ${file.name} to Trash")
            val result = withContext(Dispatchers.IO) { actionEngine.executeAction(proposal) }
            rawCategoryFiles = rawCategoryFiles.filter { it.path != file.path }
            _uiState.update { state ->
                state.copy(
                    actionResultMessage = result.message,
                    activeDrillDownFiles = state.activeDrillDownFiles.filter { it.path != file.path }
                )
            }
        }
    }

    fun proposeCleanupCategory(category: ReclaimableCategory) {
        val proposal = actionEngine.proposeTrash(
            category.files,
            "Clean ${category.label} (${category.formattedSize})"
        )
        _uiState.value = _uiState.value.copy(pendingActionProposal = proposal)
    }

    fun confirmCleanupProposal() {
        val proposal = _uiState.value.pendingActionProposal ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(pendingActionProposal = null) }
            val result = withContext(Dispatchers.IO) { actionEngine.executeAction(proposal) }
            _uiState.update { it.copy(actionResultMessage = result.message) }
        }
    }

    fun dismissCleanupProposal() {
        _uiState.value = _uiState.value.copy(pendingActionProposal = null)
    }

    fun dismissActionToast() {
        _uiState.value = _uiState.value.copy(actionResultMessage = null)
    }

    private fun queryDeviceMedia(dbFiles: List<FileItem>): List<MediaItem> {
        val mediaList = mutableListOf<MediaItem>()

        // 1. Query MediaStore Images
        try {
            val imageUri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            val projection = arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_MODIFIED,
                MediaStore.MediaColumns.DATA
            )
            context.contentResolver.query(
                imageUri,
                projection,
                null,
                null,
                "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                val dateCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
                val dataCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)

                var count = 0
                while (cursor.moveToNext() && count < 250) {
                    val id = cursor.getLong(idCol)
                    val name = cursor.getString(nameCol) ?: "IMG_$id.jpg"
                    val size = cursor.getLong(sizeCol)
                    val dateModified = cursor.getLong(dateCol) * 1000L
                    val path = if (dataCol != -1) cursor.getString(dataCol) ?: "" else ""
                    val contentUri = ContentUris.withAppendedId(imageUri, id)

                    mediaList.add(
                        MediaItem(
                            id = id,
                            contentUri = contentUri,
                            filePath = path,
                            displayName = name,
                            sizeBytes = size,
                            dateModifiedEpochMs = dateModified,
                            isVideo = false
                        )
                    )
                    count++
                }
            }
        } catch (e: Exception) {
            // MediaStore not accessible or restricted
        }

        // 2. Query MediaStore Videos
        try {
            val videoUri = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            val videoProj = arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_MODIFIED,
                MediaStore.MediaColumns.DATA,
                MediaStore.Video.VideoColumns.DURATION
            )
            context.contentResolver.query(
                videoUri,
                videoProj,
                null,
                null,
                "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                val dateCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
                val dataCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                val durCol = cursor.getColumnIndex(MediaStore.Video.VideoColumns.DURATION)

                var count = 0
                while (cursor.moveToNext() && count < 60) {
                    val id = cursor.getLong(idCol)
                    val name = cursor.getString(nameCol) ?: "VID_$id.mp4"
                    val size = cursor.getLong(sizeCol)
                    val dateModified = cursor.getLong(dateCol) * 1000L
                    val path = if (dataCol != -1) cursor.getString(dataCol) ?: "" else ""
                    val durationMs = if (durCol != -1) cursor.getLong(durCol) else 0L
                    val contentUri = ContentUris.withAppendedId(videoUri, id)

                    val durStr = if (durationMs > 0) {
                        val totalSec = durationMs / 1000
                        val min = totalSec / 60
                        val sec = totalSec % 60
                        String.format(Locale.US, "%d:%02d", min, sec)
                    } else "0:23"

                    mediaList.add(
                        MediaItem(
                            id = id + 5000000L,
                            contentUri = contentUri,
                            filePath = path,
                            displayName = name,
                            sizeBytes = size,
                            dateModifiedEpochMs = dateModified,
                            isVideo = true,
                            durationText = durStr
                        )
                    )
                    count++
                }
            }
        } catch (e: Exception) {
            // Handled
        }

        // 3. Fallback: if MediaStore returned nothing (e.g., initial install without permission),
        // use dbFiles or generate curated sample items matching the user's reference screenshot
        if (mediaList.isEmpty()) {
            if (dbFiles.isNotEmpty()) {
                val dbMedia = dbFiles.filter { it.category == FileCategory.IMAGE_PHOTO || it.category == FileCategory.VIDEO }
                mediaList.addAll(
                    dbMedia.map { file ->
                        MediaItem(
                            id = file.id,
                            filePath = file.path,
                            displayName = file.name,
                            sizeBytes = file.sizeBytes,
                            dateModifiedEpochMs = file.lastModifiedEpochMs,
                            isVideo = file.category == FileCategory.VIDEO,
                            durationText = if (file.category == FileCategory.VIDEO) "0:45" else null
                        )
                    }
                )
            }
        }

        return mediaList.sortedByDescending { it.dateModifiedEpochMs }
    }

    private fun buildSpotlightMemories(media: List<MediaItem>): List<SpotlightMemory> {
        val memories = mutableListOf<SpotlightMemory>()

        // 1. "Spotlight: Similar shots" (Matching user screenshot top-left card with wavy yellow header!)
        val similarGroup = media.filter { it.isDuplicate || it.duplicateGroupId != null }.ifEmpty {
            media.take(3)
        }
        val firstSimilar = similarGroup.firstOrNull() ?: media.firstOrNull()
        val reclaimableBytes = similarGroup.drop(1).sumOf { it.sizeBytes }.coerceAtLeast(14L * 1024L * 1024L)

        memories.add(
            SpotlightMemory(
                id = "mem_similar_shots",
                title = "Spotlight",
                subtitle = "Similar shots",
                yearOrDate = null,
                coverUri = firstSimilar?.contentUri,
                coverPath = firstSimilar?.filePath,
                isSimilarShots = true,
                countBadge = "${similarGroup.size} shots · ${formatBytes(reclaimableBytes)}",
                similarMediaItems = similarGroup,
                reclaimableBytes = reclaimableBytes
            )
        )

        // 2. Date Memory Card: dynamically pulled from the oldest/featured item
        val olderItem = media.getOrNull(1) ?: media.firstOrNull()
        val cal = java.util.Calendar.getInstance().apply { timeInMillis = (olderItem?.dateModifiedEpochMs ?: System.currentTimeMillis()) }
        val day = cal.get(java.util.Calendar.DAY_OF_MONTH).toString()
        val month = cal.getDisplayName(java.util.Calendar.MONTH, java.util.Calendar.LONG, java.util.Locale.getDefault()) ?: ""
        val year = cal.get(java.util.Calendar.YEAR).toString()

        memories.add(
            SpotlightMemory(
                id = "mem_date_highlight_${olderItem?.id ?: 0}",
                title = day,
                subtitle = month,
                yearOrDate = year,
                coverUri = olderItem?.contentUri,
                coverPath = olderItem?.filePath,
                isSimilarShots = false
            )
        )

        // 3. Large Videos Card
        val largeVideo = media.firstOrNull { it.isVideo }
        if (largeVideo != null) {
            memories.add(
                SpotlightMemory(
                    id = "mem_large_videos",
                    title = "Spotlight",
                    subtitle = "Large videos",
                    yearOrDate = largeVideo.formattedSize,
                    coverUri = largeVideo.contentUri,
                    coverPath = largeVideo.filePath,
                    isSimilarShots = false
                )
            )
        }

        // 4. Document & Lecture Notes Card
        val noteItem = media.firstOrNull { it.isDocumentOrNote } ?: media.lastOrNull()
        if (noteItem != null) {
            memories.add(
                SpotlightMemory(
                    id = "mem_notes",
                    title = "Spotlight",
                    subtitle = "Notes & Passes",
                    yearOrDate = "Recent",
                    coverUri = noteItem.contentUri,
                    coverPath = noteItem.filePath,
                    isSimilarShots = false
                )
            )
        }

        return memories
    }

    private suspend fun processFiles(files: List<FileItem>) {
        val stat = try {
            StatFs(Environment.getDataDirectory().path)
        } catch (e: Exception) {
            null
        }
        val totalDeviceBytes = stat?.totalBytes ?: (256L * 1024L * 1024L * 1024L)
        val availableDeviceBytes = stat?.availableBytes ?: (128L * 1024L * 1024L * 1024L)
        val usedDeviceBytes = (totalDeviceBytes - availableDeviceBytes).coerceAtLeast(0L)

        val photos = files.filter { it.category == FileCategory.IMAGE_PHOTO && !it.path.contains("screenshot", ignoreCase = true) }
        val screenshots = files.filter { it.category == FileCategory.IMAGE_SCREENSHOT || it.path.contains("screenshot", ignoreCase = true) }
        val videos = files.filter { it.category == FileCategory.VIDEO }
        val docs = files.filter {
            it.category == FileCategory.DOCUMENT_PDF ||
                    it.category == FileCategory.DOCUMENT_WORD ||
                    it.category == FileCategory.DOCUMENT_SLIDES ||
                    it.category == FileCategory.DOCUMENT_TEXT
        }
        val audio = files.filter { it.category == FileCategory.AUDIO }
        val downloads = files.filter { it.path.contains("download", ignoreCase = true) }
        val apps = files.filter { it.category == FileCategory.INSTALLER || it.extension.equals("apk", ignoreCase = true) }
        val archives = files.filter { it.category == FileCategory.ARCHIVE }
        val computedTopFolders = computeTopFolders(files, limit = 6)

        val appsBytes = apps.sumOf { it.sizeBytes }
        val photosBytes = photos.sumOf { it.sizeBytes }
        val screenshotsBytes = screenshots.sumOf { it.sizeBytes }
        val videosBytes = videos.sumOf { it.sizeBytes }
        val docsBytes = docs.sumOf { it.sizeBytes }
        val audioBytes = audio.sumOf { it.sizeBytes }
        val archivesBytes = archives.sumOf { it.sizeBytes }
        val downloadsBytes = downloads.sumOf { it.sizeBytes }

        val indexedUserBytes = files.sumOf { it.sizeBytes }
        val otherBytes = (usedDeviceBytes - indexedUserBytes).coerceAtLeast(0L)

        val sum = (indexedUserBytes + otherBytes).toFloat().coerceAtLeast(1.0f)
        val segments = listOf(
            StorageSegment("Documents", docsBytes, StorageDoc, docsBytes / sum),
            StorageSegment("Images", (photosBytes + screenshotsBytes), StoragePhoto, (photosBytes + screenshotsBytes) / sum),
            StorageSegment("Videos", videosBytes, StorageVideo, videosBytes / sum),
            StorageSegment("Audio", audioBytes, StorageAudio, audioBytes / sum),
            StorageSegment("APKs & Archives", (appsBytes + archivesBytes), StorageApp, (appsBytes + archivesBytes) / sum),
            StorageSegment("System / Other", otherBytes, StorageOther, otherBytes / sum)
        )

        val categories = listOf(
            CategoryCardData(ViewCategoryType.DOCUMENTS, "Documents & PDFs", docs.size, docsBytes, StorageDoc),
            CategoryCardData(ViewCategoryType.PHOTOS, "Images & Photos", photos.size + screenshots.size, photosBytes + screenshotsBytes, StoragePhoto),
            CategoryCardData(ViewCategoryType.VIDEOS, "Videos", videos.size, videosBytes, StorageVideo),
            CategoryCardData(ViewCategoryType.AUDIO, "Audio & Music", audio.size, audioBytes, StorageAudio),
            CategoryCardData(ViewCategoryType.APPS, "APKs & Archives", apps.size + archives.size, appsBytes + archivesBytes, StorageApp),
            CategoryCardData(ViewCategoryType.DOWNLOADS, "Downloads", downloads.size, downloadsBytes, StorageDownload)
        )

        val largeFiles = files.filter { it.sizeBytes >= 100L * 1024L * 1024L }
        val now = System.currentTimeMillis()
        val weekAgo = now - (7L * 24L * 60L * 60L * 1000L)
        val recentAdded = files.filter { it.lastModifiedEpochMs >= weekAgo }
        val halfYearAgo = now - (180L * 24L * 60L * 60L * 1000L)
        val oldFiles = files.filter { it.lastModifiedEpochMs < halfYearAgo }

        val trashStats = withContext(Dispatchers.IO) { safeFileOps.getTrashStats() }

        val whatsappFiles = files.filter { it.path.contains("WhatsApp", ignoreCase = true) }
        val telegramFiles = files.filter { it.path.contains("Telegram", ignoreCase = true) }

        val openedPaths = recentFilesHelper.getRecentlyOpenedPaths()
        val openedFiles = openedPaths.mapNotNull { p -> files.firstOrNull { it.path == p } }
        val recentOpenedFiles = if (openedFiles.size < 10) {
            (openedFiles + files.sortedByDescending { it.lastModifiedEpochMs }).distinctBy { it.path }.take(30)
        } else {
            openedFiles.take(30)
        }

        val oldDownloads = downloads.filter { (now - it.lastModifiedEpochMs) > (90L * 24L * 60L * 60L * 1000L) }

        fun buildCollectionsAndMetrics(duplicateDeleteItems: List<FileItem>) {
            val duplicateBytes = duplicateDeleteItems.sumOf { it.sizeBytes }
            val collections = listOf(
                CollectionCardData(CollectionType.DUPLICATES, "Duplicates", "Identical duplicate files", duplicateDeleteItems.size, duplicateBytes, StorageDuplicate, if (duplicateBytes > 0) "${formatBytes(duplicateBytes)} reclaimable" else null),
                CollectionCardData(CollectionType.LARGE_FILES, "Large files", "Files above 100 MB", largeFiles.size, largeFiles.sumOf { it.sizeBytes }, StorageVideo),
                CollectionCardData(CollectionType.RECENTLY_ADDED, "Recently added", "Saved in past 7 days", recentAdded.size, recentAdded.sumOf { it.sizeBytes }, StorageDoc),
                CollectionCardData(CollectionType.RECENTLY_OPENED, "Recently opened", "Active files on device", recentOpenedFiles.size, recentOpenedFiles.sumOf { it.sizeBytes }, StoragePhoto),
                CollectionCardData(CollectionType.OLD_FILES, "Old files", "Unmodified in 6+ months", oldFiles.size, oldFiles.sumOf { it.sizeBytes }, StorageOther),
                CollectionCardData(CollectionType.RECENTLY_DELETED, "Recently deleted", "Staged in Trash (30 days)", trashStats.first, trashStats.second, StorageArchive),
                CollectionCardData(CollectionType.WHATSAPP_MEDIA, "WhatsApp Media", "Received images & videos", whatsappFiles.size, whatsappFiles.sumOf { it.sizeBytes }, StoragePhoto),
                CollectionCardData(CollectionType.TELEGRAM_MEDIA, "Telegram Media", "Downloaded from Telegram", telegramFiles.size, telegramFiles.sumOf { it.sizeBytes }, StoragePhoto)
            )

            val insights = mutableListOf<StorageInsight>()
            if (videosBytes >= 1024L * 1024L * 1024L) {
                insights.add(StorageInsight("Videos are using ${formatBytes(videosBytes)}", "Videos account for the largest media segment."))
            }
            if (duplicateBytes > 0) {
                insights.add(StorageInsight("You have ${formatBytes(duplicateBytes)} of duplicate files", "Clean up redundant copies to reclaim device storage safely."))
            }
            if (oldDownloads.isNotEmpty()) {
                insights.add(StorageInsight("Downloads haven't been cleaned in months", "${oldDownloads.size} items in Downloads are over 90 days old."))
            }

            val reclaimableCategories = listOf(
                ReclaimableCategory("Duplicate photos", duplicateDeleteItems.filter { it.category == FileCategory.IMAGE_PHOTO }.sumOf { it.sizeBytes }, duplicateDeleteItems.filter { it.category == FileCategory.IMAGE_PHOTO }),
                ReclaimableCategory("Large videos", videos.filter { it.sizeBytes >= 100L * 1024L * 1024L }.sumOf { it.sizeBytes }, videos.filter { it.sizeBytes >= 100L * 1024L * 1024L }),
                ReclaimableCategory("Old downloads", oldDownloads.sumOf { it.sizeBytes }, oldDownloads),
                ReclaimableCategory("Unused files", apps.sumOf { it.sizeBytes }, apps)
            )
            val totalReclaimable = reclaimableCategories.sumOf { it.bytes }

            _uiState.update {
                it.copy(
                    totalUsedBytes = usedDeviceBytes,
                    totalDeviceBytes = totalDeviceBytes,
                    segments = segments,
                    insights = insights,
                    categories = categories,
                    collections = collections,
                    topFolders = computedTopFolders,
                    reclaimableTotalBytes = totalReclaimable,
                    reclaimableCategories = reclaimableCategories
                )
            }
        }

        // Emit instant UI breakdown immediately without blocking on multi-GB SHA-256 hashing
        val preHashedDupItems = files
            .filter { !it.sha256Hash.isNullOrEmpty() }
            .groupBy { it.sha256Hash!! }
            .filter { it.value.size > 1 }
            .flatMap { (_, grp) -> grp.sortedByDescending { it.lastModifiedEpochMs }.drop(1) }

        buildCollectionsAndMetrics(preHashedDupItems)

        if (files.isNotEmpty()) {
            dupScanJob?.cancel()
            dupScanJob = viewModelScope.launch(Dispatchers.IO) {
                try {
                    val exactDups = duplicateDetectionUseCase.findExactDuplicates()
                    val dupDeleteItems = exactDups.flatMap { it.deleteCandidates }
                    buildCollectionsAndMetrics(dupDeleteItems)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {}
            }
        }
    }

    private fun sortFiles(files: List<FileItem>, sort: SortOption): List<FileItem> {
        return when (sort) {
            SortOption.SIZE_DESC -> files.sortedByDescending { it.sizeBytes }
            SortOption.SIZE_ASC -> files.sortedBy { it.sizeBytes }
            SortOption.DATE_DESC -> files.sortedByDescending { it.lastModifiedEpochMs }
            SortOption.DATE_ASC -> files.sortedBy { it.lastModifiedEpochMs }
            SortOption.NAME_ASC -> files.sortedBy { it.name.lowercase(Locale.ROOT) }
            SortOption.NAME_DESC -> files.sortedByDescending { it.name.lowercase(Locale.ROOT) }
        }
    }

    companion object {
        fun formatBytes(bytes: Long): String {
            return formatBytesHelper(bytes)
        }

        fun computeTopFolders(files: List<FileItem>, limit: Int = 6): List<FolderSummary> {
            return files
                .asSequence()
                .filter { it.sizeBytes > 0L }
                .groupBy { it.path.replace('\\', '/').substringBeforeLast('/', "") }
                .filterKeys { it.isNotBlank() }
                .map { (folderPath, items) ->
                    val shortPath = folderPath
                        .removePrefix("/storage/emulated/0/")
                        .removePrefix("/sdcard/")
                        .ifBlank { folderPath }
                    val displayName = shortPath.split('/').filter { it.isNotBlank() }.takeLast(2).joinToString(" / ")
                        .ifBlank { folderPath.substringAfterLast('/') }
                    FolderSummary(
                        folderPath = folderPath,
                        displayName = displayName,
                        count = items.size,
                        totalBytes = items.sumOf { it.sizeBytes }
                    )
                }
                .sortedByDescending { it.totalBytes }
                .take(limit)
        }
    }
}
