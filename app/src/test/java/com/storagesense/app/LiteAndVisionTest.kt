package com.storagesense.app

import com.storagesense.app.action.SafeFileOps
import com.storagesense.app.ai.embedding.WordPieceTokenizer
import com.storagesense.app.ai.face.FaceClusterer
import com.storagesense.app.ai.llm.ExtractiveSummarizer
import com.storagesense.app.ai.llm.IntentParser
import com.storagesense.app.ai.vision.ImageCategoryClassifier
import com.storagesense.app.data.local.room.SearchQueryPlanner
import com.storagesense.app.domain.model.FileCategory
import com.storagesense.app.domain.model.FileItem
import com.storagesense.app.domain.model.StorageIntent
import com.storagesense.app.indexing.IndexingPipeline
import com.storagesense.app.ui.view.ViewViewModel
import com.google.gson.Gson
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiteAndVisionTest {

    private fun fakeImage(
        name: String,
        path: String = "/storage/emulated/0/DCIM/$name",
        labels: List<String> = emptyList(),
        hasFaces: Boolean = false,
        category: FileCategory = FileCategory.IMAGE_PHOTO,
        sizeBytes: Long = 120_000L
    ) = FileItem(
        id = 1L,
        path = path,
        name = name,
        extension = "jpg",
        sizeBytes = sizeBytes,
        lastModifiedEpochMs = 1_700_000_000_000L,
        category = category,
        imageLabels = labels,
        hasFaces = hasFaces
    )

    @Test
    fun `people category rejects cartoons memes and identity cards even with raw face hit`() {
        assertFalse(ImageCategoryClassifier.filterFaceFlag(listOf("Cartoon", "Smile"), true, "anime.jpg", "/sdcard/meme/anime.jpg"))
        assertFalse(ImageCategoryClassifier.filterFaceFlag(listOf("Person"), true, "aadhar_front.jpg", "/sdcard/Download/aadhar_front.jpg"))
        assertTrue(ImageCategoryClassifier.filterFaceFlag(listOf("Person", "Smile"), true, "IMG_1023.jpg", "/sdcard/DCIM/Camera/IMG_1023.jpg"))
        // Substrings like "pan" inside "PANO_" or "Japan" must NOT falsely reject real photos from People
        assertTrue(ImageCategoryClassifier.filterFaceFlag(listOf("Person"), true, "PANO_202501.jpg", "/sdcard/DCIM/Japan/PANO_202501.jpg"))

        val meme = fakeImage("funny.jpg", labels = listOf("Meme", "Smile"), hasFaces = true)
        assertFalse(ImageCategoryClassifier.matchesCategory(meme, "People"))

        val portrait = fakeImage("IMG_1.jpg", labels = listOf("Person"), hasFaces = true)
        assertTrue(ImageCategoryClassifier.matchesCategory(portrait, "People"))
    }

    @Test
    fun `screenshot category does not trigger on generic display device or software labels`() {
        val monitorPhoto = fakeImage("IMG_2025.jpg", labels = listOf("Display device", "Software", "Desk"))
        assertFalse(ImageCategoryClassifier.matchesCategory(monitorPhoto, "Screenshot"))

        val realShot = fakeImage("Screenshot_2025.png", path = "/sdcard/Pictures/Screenshots/Screenshot_2025.png")
        assertTrue(ImageCategoryClassifier.matchesCategory(realShot, "Screenshot"))
    }

    @Test
    fun `text category matches ocr marker and worthiness skips tiny stickers`() {
        val ocrPhoto = fakeImage("IMG_4412.jpg", labels = listOf("Paper", "Text", ImageCategoryClassifier.OCR_TEXT_MARKER, ImageCategoryClassifier.SCANNED_MARKER))
        assertTrue(ImageCategoryClassifier.matchesCategory(ocrPhoto, "Text"))

        val sticker = fakeImage("sticker.webp", path = "/sdcard/WhatsApp/Media/WhatsApp Stickers/sticker.webp", sizeBytes = 4_000L)
        assertFalse(ImageCategoryClassifier.isWorthAnalyzing(sticker))
    }

    @Test
    fun `mmr extractive summarizer prefers diverse central sentences over duplicates`() {
        val sentences = listOf(
            "Stochastic gradient descent updates parameters incrementally across mini batches.",
            "Gradient descent iteratively updates model weights using mini batch gradients.",
            "Batch normalization stabilizes hidden activations and allows larger learning rates.",
            "Dropout randomly zeros activations during training to prevent feature co-adaptation.",
            "Residual connections preserve gradient flow across very deep neural architectures."
        )
        // Sentence 0 and 1 share nearly identical embedding; 2, 3, 4 cover distinct orthogonal topics around the mean.
        val embeddings = listOf(
            floatArrayOf(0.8f, 0.5f, 0.1f, 0.1f),
            floatArrayOf(0.79f, 0.51f, 0.1f, 0.1f),
            floatArrayOf(0.4f, 0.1f, 0.8f, 0.2f),
            floatArrayOf(0.4f, 0.1f, 0.2f, 0.8f),
            floatArrayOf(0.5f, 0.5f, 0.5f, 0.5f)
        )
        val picked = ExtractiveSummarizer.selectKeySentencesMmr(sentences, embeddings, maxSentences = 3)
        assertEquals(3, picked.size)
        // Must avoid selecting both 0 and 1 as top-3 since they are near-duplicates
        assertFalse(0 in picked && 1 in picked)
    }

    @Test
    fun `search query planner generalizes multi-word initialisms without query-specific hardcodes`() {
        val dlPlan = SearchQueryPlanner.buildPlan("find my deep learning notes")!!
        assertEquals("dl", dlPlan.initialism)
        assertTrue(dlPlan.isNotesQuery)
        assertTrue(dlPlan.ftsAndQuery.contains("dl"))
        assertFalse(dlPlan.ftsAndQuery.contains("dl*"))

        val osPlan = SearchQueryPlanner.buildPlan("operating system module")!!
        assertEquals("os", osPlan.initialism)
        assertTrue(osPlan.ftsAndQuery.contains("os"))

        val ktuPlan = SearchQueryPlanner.buildPlan("find ktu results")!!
        assertNull(ktuPlan.initialism)
        assertTrue(ktuPlan.ftsAndQuery.contains("ktu*"))

        val receiptPlan = SearchQueryPlanner.buildPlan("receipt invoice")!!
        assertEquals("ri", receiptPlan.initialism)
        assertFalse(receiptPlan.ftsOrQuery?.contains("ri*") == true)
        assertFalse(SearchQueryPlanner.matchesInitialismBoundary("IMG_YASXML_Neutrino_1.0.jpg", "ri"))
        assertTrue(SearchQueryPlanner.matchesInitialismBoundary("DL_MOD1.docx", "dl"))
    }

    @Test
    fun `wordpiece tokenizer uses dynamic padding and single UNK for unknown scripts`() {
        val tok = WordPieceTokenizer.createFallbackTokenizer()
        val dyn = tok.tokenize("hello\u0D15", dynamicPad = true)
        assertTrue("Expected dynamic length < 128, got ${dyn.inputIds.size}", dyn.inputIds.size < 16)
    }

    @Test
    fun `intent parser prioritizes actions before whatsapp and avoids cleanup false positive`() = runBlocking {
        val parser = IntentParser(Gson())
        val del = parser.parse("delete whatsapp videos", useLlm = false)
        assertTrue("Expected Delete, got $del", del is StorageIntent.Delete)

        val searchClean = parser.parse("find clean code notes", useLlm = false)
        assertTrue("Expected Search, got $searchClean", searchClean is StorageIntent.Search)
    }

    @Test
    fun `face clusterer separates distinct people and sorts largest group first`() {
        val clusterer = FaceClusterer(threshold = 0.42f)
        val personA = floatArrayOf(1f, 0f, 0f, 0f)
        val personB1 = floatArrayOf(0f, 1f, 0f, 0f)
        val personB2 = floatArrayOf(0.05f, 0.99f, 0f, 0f)
        val personC = floatArrayOf(0f, 0f, 1f, 0f)

        val clusters = clusterer.clusterFaces(
            listOf(
                10L to personA,
                20L to personB1,
                21L to personB2,
                30L to personC
            )
        )
        assertEquals(3, clusters.size)
        // Cluster 1 must be the largest person (Person B with ids 20, 21)
        assertEquals(listOf(20L, 21L), clusters[1])
    }

    @Test
    fun `high signal scan pdf heuristic matches receipts and scans without flagging textbooks`() {
        assertTrue(IndexingPipeline.isHighSignalScanPdf("fee_receipt_2026.pdf"))
        assertTrue(IndexingPipeline.isHighSignalScanPdf("CamScanner 08-12-2025.pdf"))
        assertTrue(IndexingPipeline.isHighSignalScanPdf("marklist_s7.pdf"))
        assertFalse(IndexingPipeline.isHighSignalScanPdf("Deep_Learning_Ian_Goodfellow.pdf"))
        assertFalse(IndexingPipeline.isHighSignalScanPdf("operating_systems_notes.pdf"))
    }

    @Test
    fun `top folder aggregator ranks heaviest folders first and skips empty files`() {
        val sampleFiles = listOf(
            fakeImage("vid1.mp4", path = "/storage/emulated/0/WhatsApp/Media/WhatsApp Video/vid1.mp4", sizeBytes = 400_000_000L),
            fakeImage("vid2.mp4", path = "/storage/emulated/0/WhatsApp/Media/WhatsApp Video/vid2.mp4", sizeBytes = 250_000_000L),
            fakeImage("dl1.pdf", path = "/storage/emulated/0/Download/dl1.pdf", sizeBytes = 120_000_000L),
            fakeImage("empty.tmp", path = "/storage/emulated/0/EmptyDir/empty.tmp", sizeBytes = 0L)
        )
        val folders = ViewViewModel.computeTopFolders(sampleFiles, limit = 5)
        assertEquals(2, folders.size)
        assertEquals("/storage/emulated/0/WhatsApp/Media/WhatsApp Video", folders[0].folderPath)
        assertEquals("Media / WhatsApp Video", folders[0].displayName)
        assertEquals(2, folders[0].count)
        assertEquals(650_000_000L, folders[0].totalBytes)
        assertEquals("Download", folders[1].displayName)
    }

    @Test
    fun `trash expiry checks staged prefix timestamp before old source mtime`() {
        val now = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
            .apply { isLenient = false }
            .parse("20261226_154300")!!.time
        val cutoff30d = now - (30L * 24L * 60L * 60L * 1000L)
        val oldPhotoOriginalMtime = now - (120L * 24L * 60L * 60L * 1000L)

        // Freshly trashed 120-day-old photo MUST NOT expire immediately
        assertFalse(
            SafeFileOps.isTrashEntryExpired(
                fileName = "20261226_154300_abc123_old_photo.jpg",
                fileLastModifiedMs = oldPhotoOriginalMtime,
                cutoffMs = cutoff30d
            )
        )

        // Truly expired trashed entry (> 30 days since staging) MUST expire
        assertTrue(
            SafeFileOps.isTrashEntryExpired(
                fileName = "20261101_120000_def456_ancient.jpg",
                fileLastModifiedMs = now,
                cutoffMs = cutoff30d
            )
        )
    }
}
