package com.storagesense.app.indexing

import android.content.Context
import com.storagesense.app.ai.face.FaceClusterHelper
import com.storagesense.app.ai.face.FaceClusterer
import com.storagesense.app.ai.vision.ImageAnalyzer
import com.storagesense.app.ai.vision.ImageCategoryClassifier
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.atomic.AtomicInteger
import com.storagesense.app.data.local.room.DocumentChunkDao
import com.storagesense.app.data.local.room.FaceClusterDao
import com.storagesense.app.data.local.room.SearchDao
import com.storagesense.app.domain.model.FileCategory
import com.storagesense.app.domain.model.FileItem
import com.storagesense.app.domain.repository.FileRepository
import com.storagesense.app.domain.repository.SearchRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.inject.Inject
import javax.inject.Singleton

enum class ScanPhase {
    IDLE,
    SCANNING_METADATA,
    INDEXING_DOCUMENTS,
    COMPLETED,
    ERROR
}

data class IndexProgress(
    val isRunning: Boolean = false,
    val phase: ScanPhase = ScanPhase.IDLE,
    val discoveredFiles: Int = 0,
    val indexedCount: Int = 0,
    val totalToIndex: Int = 0,
    val currentFileName: String = "",
    val message: String = ""
)

@Singleton
class StorageIndexManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val fileScanner: FileScanner,
    private val indexingPipeline: IndexingPipeline,
    private val fileRepository: FileRepository,
    private val searchRepository: SearchRepository,
    private val searchDao: SearchDao,
    private val chunkDao: DocumentChunkDao,
    private val imageAnalyzer: ImageAnalyzer,
    private val faceDetectionEngine: com.storagesense.app.ai.face.FaceDetectionEngine,
    private val faceClusterer: FaceClusterer,
    private val faceClusterDao: FaceClusterDao
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _progress = MutableStateFlow(IndexProgress())
    val progress: StateFlow<IndexProgress> = _progress.asStateFlow()

    @Volatile
    private var scanJob: Job? = null
    private val scanLock = Any()

    fun startFastDocumentChunking() {
        synchronized(scanLock) {
            if (scanJob?.isActive == true) return
            scanJob = scope.launch {
                runFastDocumentChunking()
            }
        }
    }

    private suspend fun runFastDocumentChunking() {
            try {
                val allDocsInDb = (fileRepository.getFilesByCategory("DOCUMENT_PDF") +
                                  fileRepository.getFilesByCategory("DOCUMENT_WORD") +
                                  fileRepository.getFilesByCategory("DOCUMENT_SLIDES") +
                                  fileRepository.getFilesByCategory("DOCUMENT_TEXT")).distinctBy { it.id }

                val chunkedFileIds = chunkDao.getChunkedFileIds().toSet()
                val docsToProcess = allDocsInDb.filter { it.id !in chunkedFileIds }.ifEmpty { allDocsInDb }

                if (docsToProcess.isNotEmpty()) {
                    _progress.value = IndexProgress(
                        isRunning = true,
                        phase = ScanPhase.INDEXING_DOCUMENTS,
                        totalToIndex = docsToProcess.size,
                        indexedCount = 0,
                        message = "Extracting text & chunks for ${docsToProcess.size} documents..."
                    )

                    for ((idx, doc) in docsToProcess.withIndex()) {
                        if (idx % 5 == 0 || idx == docsToProcess.size - 1) {
                            _progress.update {
                                it.copy(
                                    indexedCount = idx + 1,
                                    currentFileName = doc.name,
                                    message = "Chunking (${idx + 1}/${docsToProcess.size}): ${doc.name}"
                                )
                            }
                        }
                        indexingPipeline.indexDocumentFast(doc)
                        yield()
                    }

                    _progress.value = IndexProgress(
                        isRunning = false,
                        phase = ScanPhase.COMPLETED,
                        indexedCount = docsToProcess.size,
                        totalToIndex = docsToProcess.size,
                        message = "Indexed ${docsToProcess.size} documents successfully!"
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _progress.value = IndexProgress(
                    isRunning = false,
                    phase = ScanPhase.ERROR,
                    message = "Document indexing error: ${e.localizedMessage}"
                )
            }
    }

    fun startScan(force: Boolean = false) {
        synchronized(scanLock) {
            if (scanJob?.isActive == true) {
                if (!force) return
                scanJob?.cancel()
            }
            scanJob = scope.launch {
                runScanInternal()
            }
        }
    }

    private suspend fun runScanInternal() {
            try {
                // Cleanup any stale/orphan FTS virtual table records before starting scan
                searchDao.cleanupOrphanFts()

                // Tier 1: Fast filesystem discovery & metadata extraction
                _progress.value = IndexProgress(
                    isRunning = true,
                    phase = ScanPhase.SCANNING_METADATA,
                    message = "Scanning storage folders..."
                )

                val scannedItems = mutableListOf<FileItem>()
                fileScanner.scanDirectories { item ->
                    scannedItems.add(item)
                    if (scannedItems.size % 20 == 0) {
                        _progress.value = _progress.value.copy(
                            discoveredFiles = scannedItems.size,
                            currentFileName = item.name,
                            message = "Found ${scannedItems.size} files..."
                        )
                    }
                }

                val scannedPaths = scannedItems.mapTo(HashSet(scannedItems.size)) { it.path }
                val staleEntries = fileRepository.getAllFiles().filter {
                    it.path !in scannedPaths && !java.io.File(it.path).exists()
                }
                for (stale in staleEntries) {
                    searchRepository.removeIndicesForFile(stale.id)
                    faceClusterDao.deleteByPath(stale.path)
                    fileRepository.deleteFileRecord(stale.id)
                }

                // Batch insert into database and retain real database IDs
                val batchSize = 250
                val filesToProcess = mutableListOf<FileItem>()
                for (chunk in scannedItems.chunked(batchSize)) {
                    val insertedIds = fileRepository.insertAll(chunk)
                    val filenamePairs = mutableListOf<Pair<Long, String>>()
                    for ((index, item) in chunk.withIndex()) {
                        val fileId = insertedIds.getOrNull(index) ?: item.id
                        val itemWithId = if (item.id != fileId) item.copy(id = fileId) else item
                        if (item.category in listOf(
                                FileCategory.DOCUMENT_PDF,
                                FileCategory.DOCUMENT_WORD,
                                FileCategory.DOCUMENT_SLIDES,
                                FileCategory.DOCUMENT_TEXT,
                                FileCategory.IMAGE_PHOTO,
                                FileCategory.IMAGE_SCREENSHOT
                            )) {
                            filesToProcess.add(itemWithId)
                        }
                        filenamePairs.add(Pair(fileId, item.name))
                    }
                    searchDao.batchIndexFilenames(filenamePairs)
                }

                _progress.value = _progress.value.copy(
                    discoveredFiles = scannedItems.size,
                    message = "Discovered ${scannedItems.size} files. Indexing document contents..."
                )

                // Tier 2: Separate documents (PDF, Word, Slides, Text) from media
                val allDocsInDb = (fileRepository.getFilesByCategory("DOCUMENT_PDF") +
                                  fileRepository.getFilesByCategory("DOCUMENT_WORD") +
                                  fileRepository.getFilesByCategory("DOCUMENT_SLIDES") +
                                  fileRepository.getFilesByCategory("DOCUMENT_TEXT")).distinctBy { it.id }

                val documentsToChunk = if (allDocsInDb.isNotEmpty()) {
                    allDocsInDb
                } else {
                    filesToProcess.filter {
                        it.category in listOf(
                            FileCategory.DOCUMENT_PDF,
                            FileCategory.DOCUMENT_WORD,
                            FileCategory.DOCUMENT_SLIDES,
                            FileCategory.DOCUMENT_TEXT
                        )
                    }
                }

                val mediaToAnalyze = filesToProcess.filter {
                    it.category in listOf(
                        FileCategory.IMAGE_PHOTO,
                        FileCategory.IMAGE_SCREENSHOT
                    )
                }

                // Phase 2: Rapid Full-Document Text Extraction & FTS Chunking (~5-15ms/doc)
                if (documentsToChunk.isNotEmpty()) {
                    _progress.value = _progress.value.copy(
                        phase = ScanPhase.INDEXING_DOCUMENTS,
                        totalToIndex = documentsToChunk.size,
                        indexedCount = 0,
                        message = "Extracting text & chunks for ${documentsToChunk.size} documents..."
                    )

                    for ((idx, doc) in documentsToChunk.withIndex()) {
                        if (idx % 10 == 0 || idx == documentsToChunk.size - 1) {
                            _progress.value = _progress.value.copy(
                                indexedCount = idx + 1,
                                currentFileName = doc.name,
                                message = "Chunking (${idx + 1}/${documentsToChunk.size}): ${doc.name}"
                            )
                        }
                        indexingPipeline.indexDocumentFast(doc)
                        yield()
                    }
                }

                // Phase 3: Parallel Media & Image Processing (4 concurrent workers for 3-4x speedup)
                if (mediaToAnalyze.isNotEmpty()) {
                    FaceClusterHelper.ensureV2ResetIfNeeded(context, faceClusterDao)
                    val prioritizedMedia = mediaToAnalyze
                        .filter { ImageCategoryClassifier.isWorthAnalyzing(it) && !ImageCategoryClassifier.hasBeenScanned(it) }
                        .sortedByDescending { it.lastModifiedEpochMs }
                        .take(800)
                    _progress.value = _progress.value.copy(
                        phase = ScanPhase.INDEXING_DOCUMENTS,
                        totalToIndex = prioritizedMedia.size,
                        indexedCount = 0,
                        message = "Analyzing images..."
                    )

                    val semaphore = Semaphore(4)
                    val processedCount = AtomicInteger(0)
                    val total = prioritizedMedia.size
                    coroutineScope {
                        prioritizedMedia.map { doc ->
                            async {
                                semaphore.withPermit {
                                    try {
                                        val visionResult = imageAnalyzer.analyzeImage(doc.path)
                                        if (visionResult.labels.isNotEmpty() || visionResult.hasFaces) {
                                            val finalDoc = doc.copy(
                                                imageLabels = visionResult.labels,
                                                hasFaces = visionResult.hasFaces
                                            )
                                            fileRepository.insertOrUpdate(finalDoc)

                                            val visibleLabels = visionResult.labels.filterNot { it.startsWith("_") }
                                            val ftsPayload = listOf(visionResult.ocrText, visibleLabels.joinToString(" "))
                                                .filter { it.isNotBlank() }
                                                .joinToString(" ")
                                            if (ftsPayload.isNotBlank()) {
                                                searchDao.indexImageOcr(finalDoc.id, finalDoc.name, ftsPayload)
                                            }
                                            if (visionResult.ocrText.isNotBlank()) {
                                                searchRepository.indexImage(finalDoc.id, visionResult.ocrText, null)
                                            }
                                        }

                                        if (visionResult.hasFaces && !faceClusterDao.hasFaceForPath(doc.path)) {
                                            val faces = faceDetectionEngine.detectFacesInFile(java.io.File(doc.path))
                                            for (face in faces) {
                                                val embedding = face.embedding
                                                val buffer = ByteBuffer.allocate(embedding.size * 4)
                                                buffer.asFloatBuffer().put(embedding)
                                                faceClusterDao.insertFace(
                                                    com.storagesense.app.ai.face.FaceClusterEntity(
                                                        imagePath = doc.path,
                                                        faceEmbedding = buffer.array(),
                                                        personClusterId = -1,
                                                        thumbnailPath = face.thumbnailPath
                                                    )
                                                )
                                            }
                                        }
                                    } catch (_: Exception) {}

                                    val done = processedCount.incrementAndGet()
                                    if (done % 10 == 0 || done == total) {
                                        _progress.update {
                                            it.copy(
                                                indexedCount = done,
                                                currentFileName = doc.name,
                                                message = "Analyzing images ($done/$total)..."
                                            )
                                        }
                                    }
                                }
                            }
                        }.awaitAll()
                    }
                }

                _progress.value = _progress.value.copy(
                    message = "Grouping faces..."
                )
                clusterAllFaces()

                _progress.value = IndexProgress(
                    isRunning = false,
                    phase = ScanPhase.COMPLETED,
                    discoveredFiles = scannedItems.size,
                    indexedCount = filesToProcess.size,
                    totalToIndex = filesToProcess.size,
                    message = "Indexing complete! ${scannedItems.size} files ready."
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _progress.value = IndexProgress(
                    isRunning = false,
                    phase = ScanPhase.ERROR,
                    message = "Scan stopped: ${e.localizedMessage}"
                )
            }
    }

    private suspend fun clusterAllFaces() {
        try {
            FaceClusterHelper.clusterAndPersist(faceClusterDao, faceClusterer)
        } catch (_: Exception) {}
    }
}
