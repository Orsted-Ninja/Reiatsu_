package com.storagesense.app.ai.face

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.media.ExifInterface
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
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
        .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
        .setContourMode(FaceDetectorOptions.CONTOUR_MODE_NONE)
        .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_NONE)
        .setMinFaceSize(0.08f)
        .build()

    private val detector = FaceDetection.getClient(options)

    /**
     * Detects faces via ML Kit with eye-landmark similarity alignment onto SFace's 112x112 canonical
     * template, computes 128-d OpenCV SFace embeddings, and saves head-padded avatar thumbnails.
     */
    suspend fun detectFacesInFile(file: File): List<DetectedFaceResult> = withContext(Dispatchers.Default) {
        if (!file.exists() || !file.canRead() || file.length() == 0L) return@withContext emptyList()

        var uprightBitmap: Bitmap? = null
        try {
            uprightBitmap = decodeOrientedBitmap(file, maxDim = 768) ?: return@withContext emptyList()
            val image = InputImage.fromBitmap(uprightBitmap, 0)
            val faces = detector.process(image).await()
            if (faces.isEmpty()) return@withContext emptyList()

            val results = mutableListOf<DetectedFaceResult>()
            for ((idx, face) in faces.withIndex()) {
                val bounds = face.boundingBox
                if (bounds.width() < 40 || bounds.height() < 40) continue

                val alignedForEmbedding = alignFace112(uprightBitmap, face) ?: continue
                try {
                    val embedding = faceEmbeddingEngine.getEmbedding(alignedForEmbedding)
                    if (embedding != null) {
                        val thumbPath = savePaddedAvatar(uprightBitmap, face, file, idx)
                        results.add(
                            DetectedFaceResult(
                                cropBitmap = null,
                                embedding = embedding,
                                thumbnailPath = thumbPath
                            )
                        )
                    }
                } finally {
                    if (!alignedForEmbedding.isRecycled) alignedForEmbedding.recycle()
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

    /**
     * Aligns detected face onto 112x112 SFace canonical template using ML Kit RIGHT_EYE/LEFT_EYE
     * landmarks without x-swapping so rotated and upside-down faces rotate properly upright.
     */
    private fun alignFace112(src: Bitmap, face: Face): Bitmap? {
        val viewerLeftEye = face.getLandmark(FaceLandmark.RIGHT_EYE)?.position
        val viewerRightEye = face.getLandmark(FaceLandmark.LEFT_EYE)?.position
        if (viewerLeftEye != null && viewerRightEye != null) {
            val dist = kotlin.math.hypot(
                (viewerRightEye.x - viewerLeftEye.x).toDouble(),
                (viewerRightEye.y - viewerLeftEye.y).toDouble()
            )
            if (dist >= 8.0) {
                val aligned = Bitmap.createBitmap(112, 112, Bitmap.Config.ARGB_8888)
                try {
                    val matrix = Matrix()
                    matrix.setPolyToPoly(
                        floatArrayOf(viewerLeftEye.x, viewerLeftEye.y, viewerRightEye.x, viewerRightEye.y), 0,
                        floatArrayOf(38.2946f, 51.6963f, 73.5318f, 51.5014f), 0,
                        2
                    )
                    Canvas(aligned).drawBitmap(src, matrix, Paint(Paint.FILTER_BITMAP_FLAG))
                    return aligned
                } catch (t: Throwable) {
                    if (!aligned.isRecycled) aligned.recycle()
                    throw t
                }
            }
        }

        val bounds = face.boundingBox
        val padX = (bounds.width() * 0.12f).toInt()
        val padY = (bounds.height() * 0.12f).toInt()
        val left = (bounds.left - padX).coerceAtLeast(0)
        val top = (bounds.top - padY).coerceAtLeast(0)
        val right = (bounds.right + padX).coerceAtMost(src.width)
        val bottom = (bounds.bottom + padY).coerceAtMost(src.height)
        val width = right - left
        val height = bottom - top
        if (width <= 20 || height <= 20) return null
        val crop = Bitmap.createBitmap(src, left, top, width, height)
        return try {
            Bitmap.createScaledBitmap(crop, 112, 112, true)
        } finally {
            if (!crop.isRecycled) crop.recycle()
        }
    }

    private fun savePaddedAvatar(src: Bitmap, face: Face, file: File, faceIndex: Int): String? {
        val bounds = face.boundingBox
        // Make a square portrait region around head + shoulders so 160x160 circle crop never stretches
        val side = (max(bounds.width(), bounds.height()) * 1.65f).toInt().coerceAtLeast(40)
        val cx = bounds.centerX()
        val cy = (bounds.centerY() - bounds.height() * 0.08f).toInt()
        val left = (cx - side / 2).coerceIn(0, (src.width - 1).coerceAtLeast(0))
        val top = (cy - side / 2).coerceIn(0, (src.height - 1).coerceAtLeast(0))
        val right = (left + side).coerceAtMost(src.width)
        val bottom = (top + side).coerceAtMost(src.height)
        val w = right - left
        val h = bottom - top
        if (w <= 20 || h <= 20) return null
        val crop = Bitmap.createBitmap(src, left, top, w, h)
        return try {
            saveFaceThumbnail(crop, file, faceIndex)
        } finally {
            if (!crop.isRecycled) crop.recycle()
        }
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
            while (largest / sample > maxDim * 2) {
                sample *= 2
            }

            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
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
                ExifInterface.ORIENTATION_TRANSPOSE -> {
                    matrix.postRotate(90f)
                    matrix.postScale(-1f, 1f)
                }
                ExifInterface.ORIENTATION_TRANSVERSE -> {
                    matrix.postRotate(270f)
                    matrix.postScale(-1f, 1f)
                }
                else -> return decoded
            }

            val rotated = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
            if (rotated !== decoded) decoded.recycle()
            rotated
        } catch (_: Throwable) {
            null
        }
    }

    private fun saveFaceThumbnail(crop: Bitmap, file: File, faceIndex: Int): String? {
        return try {
            val facesDir = File(context.cacheDir, "faces")
            if (!facesDir.exists()) facesDir.mkdirs()
            val pathKey = fnv64Hex(file.absolutePath)
            val thumbName = "face2_${pathKey}_$faceIndex.jpg"
            val thumbFile = File(facesDir, thumbName)
            if (!thumbFile.exists()) {
                val scaled = if (crop.width != 160 || crop.height != 160) {
                    Bitmap.createScaledBitmap(crop, 160, 160, true)
                } else crop
                val tempFile = File(facesDir, "${thumbName}.${Thread.currentThread().id}.tmp")
                try {
                    tempFile.outputStream().use { out ->
                        scaled.compress(Bitmap.CompressFormat.JPEG, 85, out)
                    }
                    if (!tempFile.renameTo(thumbFile)) {
                        tempFile.delete()
                    }
                } finally {
                    if (scaled !== crop && !scaled.isRecycled) scaled.recycle()
                }
            }
            if (thumbFile.exists()) thumbFile.absolutePath else null
        } catch (_: Exception) {
            null
        }
    }

    private fun fnv64Hex(input: String): String {
        var h = -0x340d631b7bdddcdbL
        for (i in input.indices) {
            h = h xor input[i].code.toLong()
            h *= 0x100000001b3L
        }
        return h.toULong().toString(16)
    }
}
