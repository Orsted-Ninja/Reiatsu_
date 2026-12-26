package com.storagesense.app.ai.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import com.storagesense.app.ai.ocr.OcrEngine
import com.storagesense.app.domain.model.FileCategory
import com.storagesense.app.domain.model.FileItem
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.max

data class VisionResult(
    val labels: List<String>,
    val hasFaces: Boolean,
    val ocrText: String = "",
    val isScreenshot: Boolean = false
)

/**
 * Shared pure-Kotlin image category classifier used across background indexing,
 * Images tab filters, and View drill-down filters.
 */
object ImageCategoryClassifier {
    const val SCANNED_MARKER = "_scanned"
    const val OCR_TEXT_MARKER = "_ocr_text"

    private val peopleKeywords = setOf(
        "person", "human", "people", "man", "men", "woman", "women", "child", "children",
        "boy", "boys", "girl", "girls", "face", "selfie", "portrait", "smile", "smiling",
        "crowd", "player", "players", "baby", "toddler", "bride", "groom", "lady", "gentleman"
    )

    private val nonPhotoFaceLabels = setOf(
        "cartoon", "illustration", "animation", "anime", "comics", "drawing", "sketch",
        "painting", "art", "meme", "toy", "doll", "mascot", "figurine", "poster", "puppet"
    )

    private val nonPhotoFacePhrases = setOf(
        "clip art", "fictional character", "animated cartoon", "graphic design"
    )

    private val TOKEN_SPLIT_REGEX = Regex("[^a-z0-9]+")

    private val nonPhotoNameTokens = setOf(
        "sticker", "stickers", "emoji", "emojis", "avatar", "meme", "memes", "cartoon", "anime",
        "icon", "icons", "aadhar", "aadhaar", "pan", "pancard", "passport", "license", "licence", "id"
    )

    private val nonPhotoPrefixes = listOf("stk-", "stk_", "id_")

    private val petKeywords = setOf(
        "pet", "pets", "dog", "dogs", "cat", "cats", "puppy", "kitten", "animal", "animals",
        "bird", "birds", "carnivore", "canidae", "felidae", "mammal", "mammals", "fauna",
        "whiskers", "snout", "tail", "fish", "hound", "terrier", "horse", "equine", "reptile"
    )

    private val foodKeywords = setOf(
        "food", "dish", "cuisine", "meal", "snack", "dessert", "breakfast", "lunch", "dinner",
        "fruit", "vegetable", "produce", "pizza", "burger", "sandwich", "salad", "bread",
        "cake", "curry", "rice", "meat", "chicken", "beef", "pork", "seafood", "drink",
        "coffee", "tea", "beverage", "soup", "noodle", "noodles", "pasta", "biryani",
        "pastry", "baking", "bakery", "sweetness", "delicacy", "ingredient", "recipe"
    )

    private val foodPhrases = setOf("fast food", "junk food", "baked goods")

    private val vehicleKeywords = setOf(
        "vehicle", "vehicles", "car", "cars", "automobile", "automobiles", "automotive",
        "truck", "trucks", "bus", "buses", "van", "vans", "motorcycle", "motorcycles",
        "scooter", "scooters", "bicycle", "bicycles", "bike", "bikes", "train", "trains",
        "airplane", "aircraft", "aeroplane", "boat", "boats", "ship", "ships", "aviation",
        "tire", "tires", "tyre", "tyres"
    )

    private val vehiclePhrases = setOf("motor vehicle", "mode of transport", "auto part")

    private val natureKeywords = setOf(
        "nature", "landscape", "tree", "trees", "plant", "plants", "flora", "flower",
        "flowers", "grass", "forest", "forests", "mountain", "mountains", "sky", "cloud",
        "clouds", "water", "river", "rivers", "lake", "lakes", "sea", "ocean", "beach",
        "beaches", "sunset", "sunrise", "sunlight", "wilderness", "outdoor", "leaf",
        "leaves", "twig", "branch", "branches", "rock", "rocks", "scenery", "field", "garden"
    )

    private val naturePhrases = setOf("natural landscape")

    private val textKeywords = setOf(
        "text", "document", "documents", "font", "paper", "newspaper", "book", "books",
        "receipt", "receipts", "invoice", "invoices", "handwriting", "poster", "posters",
        "publication", "whiteboard", "signage", "diagram", "presentation",
        "ticket", "tickets", "bill", "bills", "letter", "note", "blackboard", "writing",
        "flyer", "brochure", "calendar", "menu", "form"
    )

    private val textNameTokens = setOf(
        "receipt", "receipts", "invoice", "invoices", "bill", "bills", "statement",
        "doc", "docs", "document", "scan", "scanned", "note", "notes",
        "aadhar", "aadhaar", "pan", "pancard", "cert", "certificate",
        "result", "results", "marksheet", "ticket", "tickets", "syllabus"
    )

    fun isWorthAnalyzing(file: FileItem): Boolean {
        if (file.sizeBytes < 15_000L) return false
        val lowerPath = file.path.lowercase()
        return !lowerPath.contains("/.") &&
            !lowerPath.contains("/cache/") &&
            !lowerPath.contains("/.thumbnails/") &&
            !lowerPath.contains("/stickers/")
    }

    fun hasBeenScanned(file: FileItem): Boolean {
        return file.imageLabels.isNotEmpty() || file.hasFaces
    }

    private fun hasHintTokenOrPrefix(name: String, path: String, tokens: Set<String>, prefixes: List<String> = emptyList()): Boolean {
        val lowerName = name.lowercase()
        if (prefixes.any { lowerName.startsWith(it) }) return true
        val pathTokens = path.lowercase().split(TOKEN_SPLIT_REGEX)
        val nameTokens = lowerName.split(TOKEN_SPLIT_REGEX)
        return nameTokens.any { it in tokens } || pathTokens.any { it in tokens }
    }

    fun isNonPhotoFace(labels: List<String>, name: String, path: String): Boolean {
        val visible = labels.filterNot { it.startsWith("_") }
        if (matchesLabels(visible, nonPhotoFaceLabels, nonPhotoFacePhrases)) return true
        return hasHintTokenOrPrefix(name, path, nonPhotoNameTokens, nonPhotoPrefixes)
    }

    fun filterFaceFlag(labels: List<String>, rawHasFaces: Boolean, name: String, path: String): Boolean {
        if (!rawHasFaces) return false
        return !isNonPhotoFace(labels, name, path)
    }

    fun isScreenshot(file: FileItem): Boolean {
        if (file.category == FileCategory.IMAGE_SCREENSHOT) return true
        val nameLower = file.name.lowercase()
        val pathLower = file.path.lowercase()
        if (nameLower.contains("screenshot") || nameLower.contains("screen_shot") || pathLower.contains("screenshot")) {
            return true
        }
        return file.imageLabels.any { !it.startsWith("_") && it.lowercase().contains("screenshot") }
    }

    fun matchesCategory(file: FileItem, category: String): Boolean {
        val visibleLabels = file.imageLabels.filterNot { it.startsWith("_") }
        val nameLower = file.name.lowercase()
        val pathLower = file.path.lowercase()

        return when (category) {
            "All" -> true
            "People" -> {
                if (isNonPhotoFace(visibleLabels, file.name, file.path)) return false
                file.hasFaces ||
                    matchesLabels(visibleLabels, peopleKeywords) ||
                    nameLower.contains("selfie") || nameLower.contains("portrait") ||
                    pathLower.contains("selfie") || pathLower.contains("portrait")
            }
            "Screenshot" -> isScreenshot(file)
            "Pet" -> matchesLabels(visibleLabels, petKeywords) ||
                hasHintTokenOrPrefix(file.name, file.path, setOf("dog", "dogs", "cat", "cats", "pet", "pets"))
            "Food" -> matchesLabels(visibleLabels, foodKeywords, foodPhrases) ||
                hasHintTokenOrPrefix(file.name, file.path, setOf("food", "recipe", "recipes"))
            "Vehicle" -> matchesLabels(visibleLabels, vehicleKeywords, vehiclePhrases) ||
                hasHintTokenOrPrefix(file.name, file.path, setOf("car", "bike", "vehicle", "motorcycle", "scooter"))
            "Nature" -> matchesLabels(visibleLabels, natureKeywords, naturePhrases)
            "Text" -> file.imageLabels.contains(OCR_TEXT_MARKER) ||
                matchesLabels(visibleLabels, textKeywords) ||
                hasHintTokenOrPrefix(file.name, file.path, textNameTokens)
            else -> true
        }
    }

    private fun matchesLabels(
        labels: List<String>,
        keywords: Set<String>,
        phrases: Set<String> = emptySet()
    ): Boolean {
        for (label in labels) {
            val lower = label.lowercase().trim()
            if (phrases.any { lower.contains(it) }) return true
            val tokens = lower.split(Regex("[^a-zA-Z0-9]+")).filter { it.isNotBlank() }
            if (tokens.any { it in keywords }) return true
        }
        return false
    }
}

@Singleton
class ImageAnalyzer @Inject constructor(
    @ApplicationContext private val context: Context,
    private val ocrEngine: OcrEngine
) {
    private val labeler = ImageLabeling.getClient(
        ImageLabelerOptions.Builder()
            .setConfidenceThreshold(0.55f)
            .build()
    )

    private val faceDetector = FaceDetection.getClient(
        FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setMinFaceSize(0.08f)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_NONE)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_NONE)
            .build()
    )

    private val ocrTriggerTokens = setOf(
        "text", "document", "font", "paper", "newspaper", "book", "receipt", "invoice",
        "handwriting", "poster", "publication", "whiteboard", "signage", "diagram",
        "presentation", "screenshot", "menu", "form", "web", "page", "software"
    )

    suspend fun analyzeImage(filePath: String): VisionResult {
        var bitmap: Bitmap? = null
        return try {
            val decoded = withContext(Dispatchers.IO) {
                val file = File(filePath)
                if (!file.exists() || !file.canRead() || file.length() == 0L) {
                    return@withContext null
                }

                val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(filePath, boundsOpts)
                val origW = boundsOpts.outWidth
                val origH = boundsOpts.outHeight
                if (origW <= 0 || origH <= 0) {
                    return@withContext null
                }

                var inSampleSize = 1
                val maxDim = max(origW, origH)
                while (maxDim / inSampleSize > 640) {
                    inSampleSize *= 2
                }

                val decodeOpts = BitmapFactory.Options().apply {
                    this.inSampleSize = inSampleSize
                    inPreferredConfig = Bitmap.Config.RGB_565
                }
                val bmp = BitmapFactory.decodeFile(filePath, decodeOpts) ?: return@withContext null
                val rotation = readExifRotationDegrees(filePath)
                Triple(file, bmp, rotation)
            } ?: return VisionResult(emptyList(), false)

            val file = decoded.first
            bitmap = decoded.second
            val rotation = decoded.third
            val image = InputImage.fromBitmap(bitmap, rotation)

            val (labelsList, facesList) = kotlinx.coroutines.coroutineScope {
                val labelsDeferred = async { labeler.process(image).await() }
                val facesDeferred = async { faceDetector.process(image).await() }
                Pair(labelsDeferred.await(), facesDeferred.await())
            }

            val rawLabels = labelsList.map { it.text }.toMutableList()
            val rawHasFaces = facesList.any { it.boundingBox.width() >= 28 && it.boundingBox.height() >= 28 }
            val hasRealFaces = ImageCategoryClassifier.filterFaceFlag(rawLabels, rawHasFaces, file.name, filePath)

            val lowerName = file.name.lowercase()
            val lowerPath = filePath.lowercase()
            val shouldRunOcr = lowerName.contains("screenshot") || lowerPath.contains("screenshot") ||
                lowerName.contains("doc") || lowerName.contains("scan") || lowerName.contains("receipt") ||
                lowerName.contains("note") || lowerName.contains("result") ||
                rawLabels.any { lbl ->
                    lbl.lowercase().split(Regex("[^a-z]+")).any { it in ocrTriggerTokens }
                }

            var ocrText = ""
            var isScreenshot = lowerName.contains("screenshot") || lowerPath.contains("screenshot")
            if (shouldRunOcr) {
                val ocrRes = ocrEngine.recognizeBitmap(bitmap, rotation)
                val alphaNumCount = ocrRes.fullText.count { it.isLetterOrDigit() }
                if (ocrRes.fullText.length >= 20 && alphaNumCount >= 12) {
                    ocrText = ocrRes.fullText
                    if (!rawLabels.contains("Text")) rawLabels.add("Text")
                    if (!rawLabels.contains(ImageCategoryClassifier.OCR_TEXT_MARKER)) {
                        rawLabels.add(ImageCategoryClassifier.OCR_TEXT_MARKER)
                    }
                    if (ocrRes.isScreenshot && !hasRealFaces) {
                        isScreenshot = true
                        if (!rawLabels.contains("Screenshot")) rawLabels.add("Screenshot")
                    }
                }
            }

            // Always add an internal scan marker so zero-label images aren't re-scanned forever
            if (!rawLabels.contains(ImageCategoryClassifier.SCANNED_MARKER)) {
                rawLabels.add(ImageCategoryClassifier.SCANNED_MARKER)
            }

            VisionResult(
                labels = rawLabels.distinct(),
                hasFaces = hasRealFaces,
                ocrText = ocrText,
                isScreenshot = isScreenshot
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("ImageAnalyzer", "Vision analysis skipped for: $filePath (${e.message})")
            VisionResult(emptyList(), false)
        } finally {
            bitmap?.recycle()
        }
    }

    private fun readExifRotationDegrees(path: String): Int {
        return try {
            when (ExifInterface(path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90
                ExifInterface.ORIENTATION_ROTATE_180 -> 180
                ExifInterface.ORIENTATION_ROTATE_270 -> 270
                else -> 0
            }
        } catch (_: Exception) {
            0
        }
    }
}
