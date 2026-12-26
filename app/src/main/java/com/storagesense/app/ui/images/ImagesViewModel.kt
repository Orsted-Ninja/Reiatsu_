package com.storagesense.app.ui.images

import android.content.Context
import android.provider.MediaStore
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.storagesense.app.action.ActionEngine
import com.storagesense.app.ai.face.FaceClusterEntity
import com.storagesense.app.ai.face.FaceClusterHelper
import com.storagesense.app.ai.face.FaceClusterer
import com.storagesense.app.ai.face.FaceDetectionEngine
import com.storagesense.app.ai.vision.ImageAnalyzer
import com.storagesense.app.ai.vision.ImageCategoryClassifier
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.atomic.AtomicInteger
import com.storagesense.app.data.local.room.FaceClusterDao
import com.storagesense.app.data.local.room.SearchDao
import com.storagesense.app.domain.model.ActionProposal
import com.storagesense.app.domain.model.FileCategory
import com.storagesense.app.domain.model.FileItem
import com.storagesense.app.domain.repository.FileRepository
import com.storagesense.app.domain.repository.SearchRepository
import com.storagesense.app.indexing.IndexingPipeline
import com.storagesense.app.indexing.ScanPhase
import com.storagesense.app.indexing.StorageIndexManager
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.inject.Inject

data class PersonCluster(
    val clusterId: Int,
    val displayName: String,
    val thumbnailPath: String?,
    val coverImagePath: String,
    val photoCount: Int,
    val faces: List<FaceClusterEntity>
)

@HiltViewModel
class ImagesViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val fileRepository: FileRepository,
    private val searchRepository: SearchRepository,
    private val searchDao: SearchDao,
    private val imageAnalyzer: ImageAnalyzer,
    private val storageIndexManager: StorageIndexManager,
    private val faceClusterDao: FaceClusterDao,
    private val faceDetectionEngine: FaceDetectionEngine,
    private val faceClusterer: FaceClusterer,
    private val actionEngine: ActionEngine,
    private val indexingPipeline: IndexingPipeline
) : ViewModel() {

    private val _images = MutableStateFlow<List<FileItem>>(emptyList())
    val images: StateFlow<List<FileItem>> = _images.asStateFlow()

    private val _selectedCategory = MutableStateFlow("All")
    val selectedCategory: StateFlow<String> = _selectedCategory.asStateFlow()

    private val _isClassifying = MutableStateFlow(false)
    val isClassifying: StateFlow<Boolean> = _isClassifying.asStateFlow()

    private val _peopleClusters = MutableStateFlow<List<PersonCluster>>(emptyList())
    val peopleClusters: StateFlow<List<PersonCluster>> = _peopleClusters.asStateFlow()

    private val _selectedPersonClusterId = MutableStateFlow<Int?>(null)
    val selectedPersonClusterId: StateFlow<Int?> = _selectedPersonClusterId.asStateFlow()

    private val _isFaceScanning = MutableStateFlow(false)
    val isFaceScanning: StateFlow<Boolean> = _isFaceScanning.asStateFlow()

    private val _faceScanProgress = MutableStateFlow("")
    val faceScanProgress: StateFlow<String> = _faceScanProgress.asStateFlow()

    private val _selectedPaths = MutableStateFlow<Set<String>>(emptySet())
    val selectedPaths: StateFlow<Set<String>> = _selectedPaths.asStateFlow()

    private val _pendingActionProposal = MutableStateFlow<ActionProposal?>(null)
    val pendingActionProposal: StateFlow<ActionProposal?> = _pendingActionProposal.asStateFlow()

    private val _detailText = MutableStateFlow<String?>(null)
    val detailText: StateFlow<String?> = _detailText.asStateFlow()

    private val _isExtractingText = MutableStateFlow(false)
    val isExtractingText: StateFlow<Boolean> = _isExtractingText.asStateFlow()

    private val _actionMessage = MutableStateFlow<String?>(null)
    val actionMessage: StateFlow<String?> = _actionMessage.asStateFlow()

    @Volatile
    private var cachedAllImages: List<FileItem> = emptyList()

    private val cacheMutex = Mutex()
    private var loadImagesJob: Job? = null
    private var filterJob: Job? = null
    private var classificationJob: Job? = null

    init {
        loadImages()
        loadFaceClusters()

        // Reactively reload whenever storage index manager completes or actions mutate files
        viewModelScope.launch {
            storageIndexManager.progress.collect { prog ->
                if (!prog.isRunning && prog.phase == ScanPhase.COMPLETED) {
                    loadImages()
                    loadFaceClusters()
                }
            }
        }
        viewModelScope.launch {
            actionEngine.actionEvents.collect {
                loadImages()
                loadFaceClusters()
            }
        }
    }

    fun loadImages() {
        loadImagesJob?.cancel()
        loadImagesJob = viewModelScope.launch {
            val imageFiles = withContext(Dispatchers.IO) {
                val dbAll = fileRepository.getAllFiles()
                val dbImages = dbAll.filter { it.category == FileCategory.IMAGE_PHOTO || it.category == FileCategory.IMAGE_SCREENSHOT }
                if (dbImages.isNotEmpty()) {
                    dbImages.sortedByDescending { it.lastModifiedEpochMs }
                } else {
                    queryMediaStoreImages()
                }
            }

            cacheMutex.withLock {
                cachedAllImages = imageFiles
            }
            filterAndDisplay(_selectedCategory.value)
            startBackgroundClassification(imageFiles)
        }
    }

    fun loadFaceClusters() {
        viewModelScope.launch(Dispatchers.IO) {
            val clusterIds = faceClusterDao.getAllPersonClusterIds()
            val list = mutableListOf<PersonCluster>()
            for (id in clusterIds) {
                val faces = faceClusterDao.getFacesForPerson(id)
                if (faces.isNotEmpty()) {
                    val firstWithName = faces.firstOrNull { !it.personName.isNullOrBlank() }
                    val name = firstWithName?.personName ?: "Person $id"
                    val thumb = faces.firstNotNullOfOrNull { it.thumbnailPath }
                    val cover = faces.first().imagePath
                    list.add(
                        PersonCluster(
                            clusterId = id,
                            displayName = name,
                            thumbnailPath = thumb,
                            coverImagePath = cover,
                            photoCount = faces.map { it.imagePath }.distinct().size,
                            faces = faces
                        )
                    )
                }
            }
            _peopleClusters.value = list
        }
    }

    fun selectPerson(clusterId: Int?) {
        _selectedPersonClusterId.value = clusterId
        filterAndDisplay(_selectedCategory.value)
    }

    fun renamePerson(clusterId: Int, newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            faceClusterDao.updatePersonName(clusterId, trimmed)
            loadFaceClusters()
        }
    }

    fun startFaceScan() {
        if (_isFaceScanning.value) return
        viewModelScope.launch(Dispatchers.Default) {
            _isFaceScanning.value = true
            _faceScanProgress.value = "Preparing face recognition..."
            try {
                withContext(Dispatchers.IO) {
                    FaceClusterHelper.ensureV2ResetIfNeeded(context, faceClusterDao)
                }

                // Skip screenshots, stickers, and images already verified to have no faces; prioritize Camera/Pictures first
                val photos = cachedAllImages
                    .filter { file ->
                        ImageCategoryClassifier.isWorthAnalyzing(file) &&
                            !ImageCategoryClassifier.isScreenshot(file) &&
                            !ImageCategoryClassifier.isNonPhotoFace(file.imageLabels, file.name, file.path) &&
                            !(ImageCategoryClassifier.SCANNED_MARKER in file.imageLabels && !file.hasFaces)
                    }
                    .sortedByDescending { file ->
                        val p = file.path.lowercase()
                        when {
                            p.contains("/dcim/") || p.contains("/camera/") -> 100
                            p.contains("/pictures/") -> 60
                            p.contains("/whatsapp") -> 40
                            else -> 10
                        }
                    }
                    .take(1500)

                val newFacesFound = AtomicInteger(0)
                val scannedCount = AtomicInteger(0)
                val total = photos.size
                val semaphore = Semaphore(4)

                coroutineScope {
                    photos.map { photo ->
                        async {
                            semaphore.withPermit {
                                val file = File(photo.path)
                                if (file.exists() && file.canRead() && !faceClusterDao.hasFaceForPath(file.absolutePath)) {
                                    val detectedFaces = faceDetectionEngine.detectFacesInFile(file)
                                    for (face in detectedFaces) {
                                        val buffer = ByteBuffer.allocate(face.embedding.size * 4)
                                        buffer.asFloatBuffer().put(face.embedding)
                                        faceClusterDao.insertFace(
                                            FaceClusterEntity(
                                                imagePath = file.absolutePath,
                                                faceEmbedding = buffer.array(),
                                                personClusterId = -1,
                                                thumbnailPath = face.thumbnailPath
                                            )
                                        )
                                        newFacesFound.incrementAndGet()
                                    }
                                }
                                val done = scannedCount.incrementAndGet()
                                if (done % 10 == 0 || done == total) {
                                    _faceScanProgress.value = "Scanning $done / $total photos..."
                                }
                            }
                        }
                    }.awaitAll()
                }

                if (newFacesFound.get() > 0 || _peopleClusters.value.isEmpty()) {
                    _faceScanProgress.value = "Grouping people..."
                    clusterAllFacesInternal()
                    loadFaceClusters()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
            } finally {
                _isFaceScanning.value = false
                _faceScanProgress.value = ""
                filterAndDisplay(_selectedCategory.value)
            }
        }
    }

    private suspend fun clusterAllFacesInternal() {
        FaceClusterHelper.clusterAndPersist(faceClusterDao, faceClusterer)
    }

    private fun queryMediaStoreImages(): List<FileItem> {
        val list = mutableListOf<FileItem>()
        val uri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.DATA
        )
        try {
            context.contentResolver.query(
                uri,
                projection,
                null,
                null,
                "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
            )?.use { cursor ->
                val nameCol = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val sizeCol = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                val dateCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                val dataCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)

                while (cursor.moveToNext() && list.size < 1500) {
                    val path = if (dataCol != -1) cursor.getString(dataCol) else null
                    if (path.isNullOrBlank()) continue
                    val file = File(path)
                    if (!file.exists() || !file.canRead()) continue

                    val name = if (nameCol != -1) cursor.getString(nameCol) ?: file.name else file.name
                    val size = if (sizeCol != -1) cursor.getLong(sizeCol) else file.length()
                    val date = if (dateCol != -1) cursor.getLong(dateCol) * 1000L else file.lastModified()
                    val ext = file.extension.lowercase()
                    val isScreenshot = name.contains("screenshot", ignoreCase = true) || path.contains("screenshot", ignoreCase = true)

                    list.add(
                        FileItem(
                            path = path,
                            name = name,
                            extension = ext,
                            sizeBytes = size,
                            lastModifiedEpochMs = date,
                            category = if (isScreenshot) FileCategory.IMAGE_SCREENSHOT else FileCategory.IMAGE_PHOTO
                        )
                    )
                }
            }
        } catch (_: Exception) {}
        return list
    }

    fun selectCategory(category: String) {
        _selectedCategory.value = category
        if (category != "People") {
            _selectedPersonClusterId.value = null
        } else if (_peopleClusters.value.isEmpty() && !_isFaceScanning.value) {
            startFaceScan()
        }
        filterAndDisplay(category)
    }

    private fun filterAndDisplay(category: String) {
        filterJob?.cancel()
        filterJob = viewModelScope.launch(Dispatchers.Default) {
            val filtered = filterImages(cachedAllImages, category)
            _images.value = filtered
        }
    }

    private fun startBackgroundClassification(images: List<FileItem>) {
        classificationJob?.cancel()
        classificationJob = viewModelScope.launch(Dispatchers.Default) {
            val toClassify = images
                .filter { ImageCategoryClassifier.isWorthAnalyzing(it) && !ImageCategoryClassifier.hasBeenScanned(it) }
                .take(1000)

            if (toClassify.isEmpty()) {
                _isClassifying.value = false
                return@launch
            }

            _isClassifying.value = true
            try {
                val updatedCount = AtomicInteger(0)
                val updatedMap = java.util.concurrent.ConcurrentHashMap<String, FileItem>()
                val semaphore = Semaphore(4)

                coroutineScope {
                    toClassify.map { item ->
                        async {
                            if (!isActive) return@async
                            semaphore.withPermit {
                                val vision = imageAnalyzer.analyzeImage(item.path)
                                if (vision.labels.isNotEmpty() || vision.hasFaces) {
                                    val updated = item.copy(
                                        imageLabels = vision.labels,
                                        hasFaces = vision.hasFaces
                                    )
                                    withContext(Dispatchers.IO) {
                                        val realId = if (updated.id != 0L) updated.id else fileRepository.insertOrUpdate(updated)
                                        if (updated.id != 0L) {
                                            fileRepository.insertOrUpdate(updated)
                                        }
                                        val visibleLabels = vision.labels.filterNot { it.startsWith("_") }
                                        val ftsPayload = listOf(vision.ocrText, visibleLabels.joinToString(" "))
                                            .filter { it.isNotBlank() }
                                            .joinToString(" ")
                                        if (ftsPayload.isNotBlank() && realId != 0L) {
                                            searchDao.indexImageOcr(realId, updated.name, ftsPayload)
                                        }
                                        if (vision.ocrText.isNotBlank() && realId != 0L) {
                                            searchRepository.indexImage(realId, vision.ocrText, null)
                                        }
                                    }
                                    updatedMap[updated.path] = updated
                                    val count = updatedCount.incrementAndGet()
                                    if (count % 24 == 0) {
                                        cacheMutex.withLock {
                                            cachedAllImages = cachedAllImages.map { updatedMap[it.path] ?: it }
                                        }
                                        filterAndDisplay(_selectedCategory.value)
                                    }
                                }
                            }
                        }
                    }.awaitAll()
                }

                if (updatedMap.isNotEmpty()) {
                    cacheMutex.withLock {
                        cachedAllImages = cachedAllImages.map { updatedMap[it.path] ?: it }
                    }
                    filterAndDisplay(_selectedCategory.value)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
            } finally {
                _isClassifying.value = false
            }
        }
    }

    private fun filterImages(allFiles: List<FileItem>, category: String): List<FileItem> {
        return when (category) {
            "All" -> allFiles
            "People" -> {
                val selectedId = _selectedPersonClusterId.value
                if (selectedId != null) {
                    val cluster = _peopleClusters.value.firstOrNull { it.clusterId == selectedId }
                    if (cluster != null) {
                        val photoPaths = cluster.faces.map { it.imagePath }.toSet()
                        allFiles.filter { it.path in photoPaths }
                    } else {
                        allFiles
                    }
                } else {
                    allFiles.filter { ImageCategoryClassifier.matchesCategory(it, "People") }
                }
            }
            else -> allFiles.filter { ImageCategoryClassifier.matchesCategory(it, category) }
        }
    }

    fun toggleSelection(path: String) {
        val cur = _selectedPaths.value
        _selectedPaths.value = if (path in cur) cur - path else cur + path
    }

    fun selectAllVisible() {
        _selectedPaths.value = _images.value.map { it.path }.toSet()
    }

    fun clearSelection() {
        _selectedPaths.value = emptySet()
    }

    fun requestTrashSelected() {
        val paths = _selectedPaths.value
        val targets = _images.value.filter { it.path in paths }
        if (targets.isEmpty()) return
        _pendingActionProposal.value = actionEngine.proposeTrash(targets, "Move ${targets.size} selected photo(s) to Trash")
    }

    fun requestTrashSingle(file: FileItem) {
        _pendingActionProposal.value = actionEngine.proposeTrash(listOf(file), "Move ${file.name} to Trash")
    }

    fun dismissPendingAction() {
        _pendingActionProposal.value = null
    }

    fun confirmPendingAction(proposal: ActionProposal) {
        viewModelScope.launch {
            val res = withContext(Dispatchers.IO) { actionEngine.executeAction(proposal) }
            val trashedPaths = proposal.targetFiles.map { it.path }.toSet()
            _pendingActionProposal.value = null
            _selectedPaths.value = _selectedPaths.value - trashedPaths
            cacheMutex.withLock {
                cachedAllImages = cachedAllImages.filterNot { it.path in trashedPaths }
            }
            _actionMessage.value = "${res.message} (staged in trash)"
            filterAndDisplay(_selectedCategory.value)
            loadFaceClusters()
        }
    }

    fun togglePin(file: FileItem) {
        viewModelScope.launch {
            val newPinned = !file.isImportant
            withContext(Dispatchers.IO) {
                val id = if (file.id != 0L) file.id else fileRepository.insertOrUpdate(file.copy(isImportant = newPinned))
                if (id != 0L) {
                    fileRepository.setImportant(id, newPinned)
                }
            }
            cacheMutex.withLock {
                cachedAllImages = cachedAllImages.map { if (it.path == file.path) it.copy(isImportant = newPinned) else it }
            }
            _actionMessage.value = if (newPinned) "Pinned ${file.name}" else "Unpinned ${file.name}"
            filterAndDisplay(_selectedCategory.value)
        }
    }

    fun prepareDetailForFile(file: FileItem) {
        _detailText.value = null
        _isExtractingText.value = false
        if (file.id <= 0L) return
        viewModelScope.launch {
            val cached = withContext(Dispatchers.IO) { searchRepository.getStoredTextForFile(file.id) }
            if (!cached.isNullOrBlank() && cached != file.name) {
                _detailText.value = cached
            }
        }
    }

    fun extractDetailText(file: FileItem) {
        if (_isExtractingText.value) return
        _isExtractingText.value = true
        viewModelScope.launch {
            val text = try {
                indexingPipeline.getOrExtractReadableText(file)
            } catch (_: Exception) {
                ""
            }
            _isExtractingText.value = false
            _detailText.value = text.ifBlank { null }
            if (text.isBlank()) {
                _actionMessage.value = "No readable text found in ${file.name}"
            }
        }
    }

    fun dismissActionMessage() {
        _actionMessage.value = null
    }
}
