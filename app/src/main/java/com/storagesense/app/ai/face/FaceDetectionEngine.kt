package com.storagesense.app.ai.face

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.max

data class DetectedFaceResult(
    val cropBitmap: Bitmap?,
    val embedding: FloatArray,
    val thumbnailPath: String? = null
)

@Singleton
class FaceDetectionEngine @Inject constructor(
    @ApplicationContext private val context: Context,
    private val faceEmbeddingEngine: FaceEmbeddingEngine
) {
    private val options = FaceDetectorOptions.Builder()
        .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
        .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_NONE)
        .setContourMode(FaceDetectorOptions.CONTOUR_MODE_NONE)
        .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_NONE)
        .setMinFaceSize(0.10f)
        .build()

    private val detector = FaceDetection.getClient(options)

    /**
     * Efficiently processes a photo file directly via Google ML Kit.
     * Extracts deep 128-d face recognition embeddings using on-device OpenCV SFace INT8 ONNX.
     * Saves a lightweight 160x160 face crop avatar to cache for Google Photos style UI.
     */
    suspend fun detectFacesInFile(file: File): List<DetectedFaceResult> = withContext(Dispatchers.Default) {
        if (!file.exists() || !file.canRead() || file.length() == 0L) return@withContext emptyList()

        var uprightBitmap: Bitmap? = null
        try {
            // Decode downsampled EXIF-upright bitmap so detection and cropping share exact coordinates
            uprightBitmap = decodeOrientedBitmap(file, maxDim = 1024) ?: return@withContext emptyList()
            val image = InputImage.fromBitmap(uprightBitmap, 0)
            val faces = detector.process(image).await()
            if (faces.isEmpty()) return@withContext emptyList()

            Log.d("FaceDetectionEngine", "Detected ${faces.size} faces in ${file.name}")

            val results = mutableListOf<DetectedFaceResult>()
            for ((idx, face) in faces.withIndex()) {
                val bounds = face.boundingBox
                val padX = (bounds.width() * 0.15f).toInt()
                val padY = (bounds.height() * 0.15f).toInt()
                val left = (bounds.left - padX).coerceAtLeast(0)
                val top = (bounds.top - padY).coerceAtLeast(0)
                val right = (bounds.right + padX).coerceAtMost(uprightBitmap.width)
                val bottom = (bounds.bottom + padY).coerceAtMost(uprightBitmap.height)
                val width = right - left
                val height = bottom - top

                val crop = if (width > 20 && height > 20) {
                    Bitmap.createBitmap(uprightBitmap, left, top, width, height)
                } else null

                if (crop != null) {
                    val embedding = faceEmbeddingEngine.getEmbedding(crop)
                    if (embedding != null) {
                        val thumbPath = saveFaceThumbnail(crop, file, idx)
                        results.add(DetectedFaceResult(cropBitmap = crop, embedding = embedding, thumbnailPath = thumbPath))
                    } else {
                        crop.recycle()
                    }
                }
            }
            results
        } catch (t: Throwable) {
            Log.e("FaceDetectionEngine", "Failed detecting faces in ${file.name}: ${t.message}")
            emptyList()
        } finally {
            uprightBitmap?.recycle()
        }
    }

    suspend fun detectFacesWithFeatures(bitmap: Bitmap): List<DetectedFaceResult> {
        val image = InputImage.fromBitmap(bitmap, 0)
        val faces = detector.process(image).await()

        val results = mutableListOf<DetectedFaceResult>()
        for (face in faces) {
            val bounds = face.boundingBox
            val padX = (bounds.width() * 0.15f).toInt()
            val padY = (bounds.height() * 0.15f).toInt()
            val left = (bounds.left - padX).coerceAtLeast(0)
            val top = (bounds.top - padY).coerceAtLeast(0)
            val right = (bounds.right + padX).coerceAtMost(bitmap.width)
            val bottom = (bounds.bottom + padY).coerceAtMost(bitmap.height)
            val width = right - left
            val height = bottom - top

            val faceCrop = if (width > 20 && height > 20) {
                Bitmap.createBitmap(bitmap, left, top, width, height)
            } else null

            if (faceCrop != null) {
                val embedding = faceEmbeddingEngine.getEmbedding(faceCrop)
                if (embedding != null) {
                    results.add(DetectedFaceResult(cropBitmap = faceCrop, embedding = embedding, thumbnailPath = null))
                } else {
                    faceCrop.recycle()
                }
            }
        }
        return results
    }

    suspend fun detectFaces(bitmap: Bitmap): List<Bitmap> {
        return detectFacesWithFeatures(bitmap).mapNotNull { it.cropBitmap }
    }

    private fun decodeOrientedBitmap(file: File, maxDim: Int): Bitmap? {
        return try {
            val boundsOptions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, boundsOptions)
            val origW = boundsOptions.outWidth
            val origH = boundsOptions.outHeight
            if (origW <= 0 || origH <= 0) return null

            var sample = 1
            val largest = max(origW, origH)
            while (largest / (sample * 2) >= maxDim) {
                sample *= 2
            }

            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
            val decoded = BitmapFactory.decodeFile(file.absolutePath, decodeOpts) ?: return null

            val orientation = try {
                ExifInterface(file.absolutePath).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            } catch (_: Exception) {
                ExifInterface.ORIENTATION_NORMAL
            }

            val matrix = Matrix()
            when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
                else -> return decoded
            }

            val rotated = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
            if (rotated != decoded) decoded.recycle()
            rotated
        } catch (_: Throwable) {
            null
        }
    }

    private fun saveFaceThumbnail(crop: Bitmap, file: File, faceIndex: Int): String? {
        return try {
            val facesDir = File(context.cacheDir, "faces")
            if (!facesDir.exists()) facesDir.mkdirs()
            val pathKey = file.absolutePath.hashCode().toUInt().toString(16)
            val thumbName = "face_${pathKey}_$faceIndex.jpg"
            val thumbFile = File(facesDir, thumbName)
            if (!thumbFile.exists()) {
                val scaled = if (crop.width > 200 || crop.height > 200) {
                    Bitmap.createScaledBitmap(crop, 160, 160, true)
                } else crop
                try {
                    thumbFile.outputStream().use { out ->
                        scaled.compress(Bitmap.CompressFormat.JPEG, 85, out)
                    }
                } finally {
                    if (scaled != crop) scaled.recycle()
                }
            }
            thumbFile.absolutePath
        } catch (_: Exception) {
            null
        }
    }
}
