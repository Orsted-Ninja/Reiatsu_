package com.storagesense.app.indexing

import com.storagesense.app.ai.clip.MobileCLIPModel
import com.storagesense.app.ai.embedding.TextEmbeddingModel
import com.storagesense.app.ai.ocr.OcrEngine
import com.storagesense.app.data.extractor.ExtractorFactory
import com.storagesense.app.domain.model.FileCategory
import com.storagesense.app.domain.model.FileItem
import com.storagesense.app.domain.repository.FileRepository
import com.storagesense.app.domain.repository.SearchRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

import com.storagesense.app.ai.face.FaceDetectionEngine
import com.storagesense.app.ai.face.FaceEmbeddingEngine
import com.storagesense.app.data.local.room.FaceClusterDao
import com.storagesense.app.ai.face.FaceClusterEntity
import android.graphics.BitmapFactory

@Singleton
class IndexingPipeline @Inject constructor(
    private val extractorFactory: ExtractorFactory,
    private val textChunker: TextChunker,
    private val textEmbeddingModel: TextEmbeddingModel,
    private val mobileClipModel: MobileCLIPModel,
    private val ocrEngine: OcrEngine,
    private val fileRepository: FileRepository,
    private val searchRepository: SearchRepository,
    private val faceDetectionEngine: FaceDetectionEngine,
    private val faceEmbeddingEngine: FaceEmbeddingEngine,
    private val faceClusterDao: FaceClusterDao
) {
    /**
     * Fully indexes a file: extracts text/OCR, creates chunks, computes embeddings, and stores index.
     */
    suspend fun indexFile(fileItem: FileItem): Boolean = withContext(Dispatchers.IO) {
        val file = File(fileItem.path)
        if (!file.exists() || !file.canRead()) return@withContext false

        // 1. Ensure file record exists in database
        val fileId = if (fileItem.id == 0L) {
            fileRepository.insertOrUpdate(fileItem)
        } else {
            fileItem.id
        }

        try {
            when (fileItem.category) {
                FileCategory.DOCUMENT_PDF,
                FileCategory.DOCUMENT_WORD,
                FileCategory.DOCUMENT_SLIDES,
                FileCategory.DOCUMENT_TEXT -> {
                    indexDocument(file, fileId, fileItem)
                }

                FileCategory.IMAGE_PHOTO,
                FileCategory.IMAGE_SCREENSHOT -> {
                    indexImage(file, fileId, fileItem)
                }

                else -> {
                    // For archives, videos, installers: index filename in FTS for quick keyword lookup
                    searchRepository.indexDocumentText(
                        fileId = fileId,
                        filename = fileItem.name,
                        textChunks = listOf(fileItem.name),
                        embeddings = null
                    )
                }
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    private suspend fun indexDocument(file: File, fileId: Long, fileItem: FileItem) {
        val extractor = extractorFactory.getExtractor(fileItem.extension) ?: return
        val extraction = extractor.extractText(file)

        var contentText = extraction.fullText
        if ((extraction.needsOcrFallback || contentText.length < 50) && fileItem.category == FileCategory.DOCUMENT_PDF) {
            // PDF OCR fallback via PdfRenderer
            val ocr = ocrEngine.recognizePdf(file)
            if (ocr.fullText.isNotBlank()) {
                contentText = ocr.fullText
            }
        }

        if (contentText.isBlank()) {
            contentText = fileItem.name
        }

        // Chunk document text (400 tokens / ~1600 chars, 80 tokens / ~320 chars overlap)
        val chunks = textChunker.chunk(contentText)
        val chunkTexts = chunks.map { it.text }

        // Embed up to 40 primary chunks to balance neural search accuracy and indexing speed
        val embeddings = chunkTexts.take(40).map { textEmbeddingModel.embed(it) }

        searchRepository.indexDocumentText(
            fileId = fileId,
            filename = fileItem.name,
            textChunks = chunkTexts,
            embeddings = embeddings
        )
    }

    /**
     * Rapid text extraction and FTS chunking WITHOUT waiting for neural embeddings (~5-15ms per doc).
     * Extracts text, creates ~400-token chunks, and inserts them into SQLite Room & FTS4 immediately.
     */
    suspend fun indexDocumentFast(fileItem: FileItem): Boolean = withContext(Dispatchers.IO) {
        val file = File(fileItem.path)
        if (!file.exists() || !file.canRead()) return@withContext false

        val fileId = if (fileItem.id == 0L) {
            fileRepository.insertOrUpdate(fileItem)
        } else {
            fileItem.id
        }

        try {
            val extractor = extractorFactory.getExtractor(fileItem.extension) ?: return@withContext false
            val extraction = extractor.extractText(file)

            var contentText = extraction.fullText
            if ((extraction.needsOcrFallback || contentText.length < 50) && fileItem.category == FileCategory.DOCUMENT_PDF) {
                if (isHighSignalScanPdf(fileItem.name) && file.length() < 5L * 1024L * 1024L) {
                    val ocr = ocrEngine.recognizePdf(file, maxPages = 2)
                    if (ocr.fullText.isNotBlank()) {
                        contentText = ocr.fullText
                    }
                }
            }

            if (contentText.isBlank()) {
                contentText = fileItem.name
            }

            val chunks = textChunker.chunk(contentText)
            val chunkTexts = if (chunks.isNotEmpty()) chunks.take(35).map { it.text } else listOf(fileItem.name)

            // Index in FTS and document_chunks table with null embeddings (instantaneous!)
            searchRepository.indexDocumentText(
                fileId = fileId,
                filename = fileItem.name,
                textChunks = chunkTexts,
                embeddings = null
            )
            true
        } catch (e: Exception) {
            false
        }
    }

    private suspend fun indexImage(file: File, fileId: Long, fileItem: FileItem) {
        // Fast Tier 1: OCR text extraction
        val ocrResult = ocrEngine.recognizeText(file)
        if (ocrResult.fullText.isNotBlank()) {
            searchRepository.indexDocumentText(
                fileId = fileId,
                filename = fileItem.name,
                textChunks = listOf(ocrResult.fullText),
                embeddings = listOf(textEmbeddingModel.embed(ocrResult.fullText))
            )
        }

        // Fast Tier 1: MobileCLIP image embedding (512-dim)
        val clipVec = mobileClipModel.embedImage(file)
        searchRepository.indexImage(
            fileId = fileId,
            ocrText = ocrResult.fullText,
            clipEmbedding = clipVec
        )

        // Face Grouping hook via Google ML Kit
        try {
            if (!faceClusterDao.hasFaceForPath(file.absolutePath)) {
                val detectedFaces = faceDetectionEngine.detectFacesInFile(file)
                for (face in detectedFaces) {
                    val embedding = face.embedding
                    val buffer = java.nio.ByteBuffer.allocate(embedding.size * 4)
                    buffer.asFloatBuffer().put(embedding)

                    val entity = FaceClusterEntity(
                        imagePath = file.absolutePath,
                        faceEmbedding = buffer.array(),
                        personClusterId = -1, // Unclustered
                        thumbnailPath = face.thumbnailPath
                    )
                    faceClusterDao.insertFace(entity)
                }
            }
        } catch (e: Exception) {
            // Ignore face detection errors for individual files
        }
    }

    /**
     * Lazy on-demand text/OCR lookup & extraction when inspecting a file in details,
     * avoiding scan-time OCR cost for huge PDFs or unread photos.
     */
    suspend fun getOrExtractReadableText(fileItem: FileItem): String = withContext(Dispatchers.IO) {
        val file = File(fileItem.path)
        val stored = searchRepository.getStoredTextForFile(fileItem.id)
        if (!stored.isNullOrBlank() && stored != fileItem.name) {
            return@withContext stored
        }
        if (!file.exists() || !file.canRead()) return@withContext ""

        val isImage = fileItem.category == FileCategory.IMAGE_PHOTO ||
            fileItem.category == FileCategory.IMAGE_SCREENSHOT ||
            fileItem.extension.lowercase() in setOf("jpg", "jpeg", "png", "webp", "bmp", "heic")

        if (isImage) {
            val ocr = ocrEngine.recognizeText(file)
            if (ocr.fullText.isNotBlank()) {
                val realId = if (fileItem.id != 0L) fileItem.id else fileRepository.insertOrUpdate(fileItem)
                if (realId != 0L) {
                    searchRepository.indexImage(realId, ocr.fullText, null)
                }
            }
            return@withContext ocr.fullText
        }

        val extractor = extractorFactory.getExtractor(fileItem.extension)
        val extracted = extractor?.extractText(file)?.fullText.orEmpty().trim()
        if (extracted.length >= 40) {
            return@withContext extracted.take(12_000)
        }

        if (fileItem.category == FileCategory.DOCUMENT_PDF && file.length() < 15L * 1024L * 1024L) {
            val ocr = ocrEngine.recognizePdf(file, maxPages = 3)
            if (ocr.fullText.isNotBlank()) {
                val realId = if (fileItem.id != 0L) fileItem.id else fileRepository.insertOrUpdate(fileItem)
                if (realId != 0L) {
                    val chunks = textChunker.chunk(ocr.fullText).map { it.text }.take(20)
                    if (chunks.isNotEmpty()) {
                        searchRepository.indexDocumentText(realId, fileItem.name, chunks, null)
                    }
                }
                return@withContext ocr.fullText
            }
        }
        extracted
    }

    companion object {
        private val SCANNED_PDF_HINTS = setOf(
            "aadhar", "aadhaar", "pan", "passport", "license", "licence",
            "receipt", "invoice", "bill", "ticket", "marklist", "grade",
            "result", "certificate", "scan", "scanned", "camscanner", "docscanner"
        )

        fun isHighSignalScanPdf(fileName: String): Boolean {
            val tokens = fileName.lowercase().split(Regex("[^a-z0-9]+")).filter { it.isNotBlank() }
            return tokens.any { t ->
                t in SCANNED_PDF_HINTS || SCANNED_PDF_HINTS.any { hint -> hint.length >= 4 && t.startsWith(hint) }
            }
        }
    }
}
