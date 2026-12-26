package com.storagesense.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Debug
import android.util.Log
import com.storagesense.app.action.ActionEngine
import com.storagesense.app.ai.embedding.TextEmbeddingModel
import com.storagesense.app.ai.face.FaceClusterer
import com.storagesense.app.ai.face.FaceDetectionEngine
import com.storagesense.app.ai.llm.ExtractiveSummarizer
import com.storagesense.app.ai.llm.OnDeviceLlmEngine
import com.storagesense.app.ai.llm.RagEngine
import com.storagesense.app.ai.vision.ImageAnalyzer
import com.storagesense.app.ai.vision.ImageCategoryClassifier
import com.storagesense.app.data.extractor.ExtractorFactory
import com.storagesense.app.domain.model.FileCategory
import com.storagesense.app.domain.repository.FileRepository
import com.storagesense.app.indexing.IndexingPipeline
import com.storagesense.app.search.HybridSearchEngine
import com.storagesense.app.ui.view.ViewViewModel
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import javax.inject.Inject
import kotlin.system.measureTimeMillis

/**
 * Debug-only Hilt receiver for verifying search ranking, MMR summaries, image classification,
 * and low-RAM footprint directly on-device via ADB without disturbing release builds.
 */
@AndroidEntryPoint
class DebugVerifyReceiver : BroadcastReceiver() {

    @Inject lateinit var hybridSearchEngine: HybridSearchEngine
    @Inject lateinit var ragEngine: RagEngine
    @Inject lateinit var imageAnalyzer: ImageAnalyzer
    @Inject lateinit var textEmbeddingModel: TextEmbeddingModel
    @Inject lateinit var onDeviceLlmEngine: OnDeviceLlmEngine
    @Inject lateinit var fileRepository: FileRepository
    @Inject lateinit var extractorFactory: ExtractorFactory
    @Inject lateinit var faceDetectionEngine: FaceDetectionEngine
    @Inject lateinit var faceClusterer: FaceClusterer
    @Inject lateinit var indexingPipeline: IndexingPipeline
    @Inject lateinit var actionEngine: ActionEngine

    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            val tag = "LITETEST"
            try {
                onDeviceLlmEngine.setGemmaEnabledByUser(false)
                textEmbeddingModel.loadModel()
                Log.i(tag, "INIT: miniLmActive=${textEmbeddingModel.isNeuralOnnxActive} gemmaEnabled=${onDeviceLlmEngine.isGemmaEnabledByUser()} ramGb=${"%.1f".format(onDeviceLlmEngine.getDeviceTotalRamGb())}")

                val queries = listOf(
                    "find ktu results",
                    "deep learning notes",
                    "operating systems",
                    "receipt invoice",
                    "aadhar"
                )
                for (q in queries) {
                    var hits = emptyList<com.storagesense.app.domain.model.SearchResult>()
                    val ms = measureTimeMillis { hits = hybridSearchEngine.searchHybrid(q, limit = 8) }
                    Log.i(tag, "QUERY '$q' -> ${hits.size} hits in ${ms}ms")
                    hits.take(5).forEachIndexed { idx, r ->
                        Log.i(tag, "  #${idx + 1}: ${r.file.name} (${r.similarityPercent}% | ${r.source}) | ${r.matchedSnippet?.take(60)}")
                    }
                }

                // Inspect image gallery & test fresh classification + OCR + cartoon filtering BEFORE long parsing
                val allImgs = (fileRepository.getFilesByCategory("IMAGE_PHOTO") + fileRepository.getFilesByCategory("IMAGE_SCREENSHOT"))
                val prevLabeled = allImgs.count { it.imageLabels.isNotEmpty() }
                val peopleCount = allImgs.count { ImageCategoryClassifier.matchesCategory(it, "People") }
                val shotCount = allImgs.count { ImageCategoryClassifier.matchesCategory(it, "Screenshot") }
                val textCount = allImgs.count { ImageCategoryClassifier.matchesCategory(it, "Text") }
                Log.i(tag, "GALLERY: total=${allImgs.size} prevLabeled=$prevLabeled filterPeople=$peopleCount filterShot=$shotCount filterText=$textCount")

                val samples = allImgs.filter { ImageCategoryClassifier.isWorthAnalyzing(it) }.take(8)
                for (img in samples) {
                    val res = imageAnalyzer.analyzeImage(img.path)
                    Log.i(tag, "IMG '${img.name}': labels=${res.labels.filterNot { it.startsWith("_") }} faces=${res.hasFaces} shot=${res.isScreenshot} ocrChars=${res.ocrText.length}")
                }

                // Test parallel face throughput & SFace [0..255] BGR + eye alignment clustering on Camera photos
                val camCandidates = allImgs.filter {
                    ImageCategoryClassifier.isWorthAnalyzing(it) &&
                        !ImageCategoryClassifier.isScreenshot(it) &&
                        (it.path.contains("/DCIM/", ignoreCase = true) || it.path.contains("/Camera/", ignoreCase = true) || it.path.contains("WhatsApp Images", ignoreCase = true))
                }.take(24)
                val sem = Semaphore(4)
                val embList = java.util.Collections.synchronizedList(mutableListOf<Pair<Long, FloatArray>>())
                val nameById = java.util.concurrent.ConcurrentHashMap<Long, String>()
                val faceMs = measureTimeMillis {
                    coroutineScope {
                        camCandidates.mapIndexed { idx, img ->
                            async {
                                sem.withPermit {
                                    val detected = faceDetectionEngine.detectFacesInFile(File(img.path))
                                    for ((fi, face) in detected.withIndex()) {
                                        val fakeId = idx * 10L + fi + 1L
                                        embList.add(fakeId to face.embedding)
                                        nameById[fakeId] = img.name
                                    }
                                }
                            }
                        }.awaitAll()
                    }
                }
                val clusters = faceClusterer.clusterFaces(embList)
                Log.i(tag, "FACES_TEST: scanned=${camCandidates.size} in ${faceMs}ms faces=${embList.size} clusters=${clusters.size}")
                clusters.forEach { (cid, ids) ->
                    Log.i(tag, "  Person $cid: count=${ids.size} sample=${ids.take(3).map { nameById[it] }}")
                }
                if (clusters.size >= 2) {
                    val reps = clusters.entries.take(3).map { (_, ids) -> embList.first { it.first == ids.first() }.second }
                    for (i in 0 until reps.size) {
                        for (j in i + 1 until reps.size) {
                            Log.i(tag, "  Inter-person cosine P${i + 1}<->P${j + 1}: ${"%.3f".format(ExtractiveSummarizer.cosine(reps[i], reps[j]))}")
                        }
                    }
                }

                // Summarize a bounded (<2 MB) document quickly in Lite Mode
                val dlHits = hybridSearchEngine.searchHybrid("deep learning notes", limit = 8)
                val target = dlHits.firstOrNull {
                    (it.file.category == FileCategory.DOCUMENT_PDF || it.file.category == FileCategory.DOCUMENT_WORD) &&
                        it.file.sizeBytes in 10_000L..2_000_000L
                }?.file ?: fileRepository.getFilesByCategory("DOCUMENT_PDF").firstOrNull { it.sizeBytes < 2_000_000L }

                if (target != null) {
                    val content = extractorFactory.getExtractor(target.extension)
                        ?.extractText(File(target.path))?.fullText.orEmpty()
                    if (content.length > 200) {
                        var sumText = ""
                        val sumMs = measureTimeMillis {
                            sumText = ragEngine.streamDocumentSummary(target, "summarize", content).toList().joinToString("")
                        }
                        Log.i(tag, "SUMMARY '${target.name}' (${sumMs}ms):\n$sumText")
                    }
                }

                // Verify new performance-bounded user features: Top Folders, On-Demand OCR/Text Extract, 30d Trash Purge
                val allDb = fileRepository.getAllFiles()
                var folders = emptyList<com.storagesense.app.ui.view.FolderSummary>()
                val folderMs = measureTimeMillis { folders = ViewViewModel.computeTopFolders(allDb, limit = 5) }
                Log.i(tag, "TOP_FOLDERS (${folderMs}ms for ${allDb.size} files): ${folders.joinToString { "${it.displayName}=${it.formattedSize}(${it.count})" }}")

                val receiptSample = allImgs.firstOrNull { ImageCategoryClassifier.matchesCategory(it, "Text") }
                if (receiptSample != null) {
                    var extracted = ""
                    val extMs = measureTimeMillis { extracted = indexingPipeline.getOrExtractReadableText(receiptSample) }
                    Log.i(tag, "EXTRACT_TEXT '${receiptSample.name}' (${extMs}ms): chars=${extracted.length} sample=${extracted.take(80).replace('\n', ' ')}")
                }

                var purged = 0
                val purgeMs = measureTimeMillis { purged = actionEngine.purgeExpiredTrashIfNeeded() }
                Log.i(tag, "TRASH_PURGE: removed=$purged in ${purgeMs}ms")

                val mem = Debug.MemoryInfo()
                Debug.getMemoryInfo(mem)
                Log.i(tag, "MEM: totalPssKb=${mem.totalPss} nativeKb=${mem.nativePss} dalvikKb=${mem.dalvikPss}")
            } catch (e: Throwable) {
                Log.e(tag, "VERIFY FAILED: ${e.message}", e)
            } finally {
                Log.i(tag, "VERIFY_DONE")
                pending.finish()
            }
        }
    }
}
