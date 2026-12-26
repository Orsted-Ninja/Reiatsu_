package com.storagesense.app.ai.clip

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.FloatBuffer
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.sqrt

@Singleton
class MobileCLIPModel @Inject constructor(
    @ApplicationContext private val context: Context
) {
    companion object {
        const val EMBEDDING_DIM = 512
        const val IMAGE_SIZE = 256
        const val MODEL_ASSET_PATH = "models/mobileclip_s2.onnx"

        // MobileCLIP normalization constants
        val MEAN = floatArrayOf(0.48145466f, 0.4578275f, 0.40821073f)
        val STD = floatArrayOf(0.26862954f, 0.26130258f, 0.27577711f)
    }

    @Volatile private var ortEnvironment: OrtEnvironment? = null
    @Volatile private var ortSession: OrtSession? = null
    @Volatile private var isLoaded = false
    private val loadMutex = kotlinx.coroutines.sync.Mutex()

    suspend fun loadModel() = withContext(Dispatchers.IO) {
        if (isLoaded) return@withContext
        loadMutex.withLock {
            if (isLoaded) return@withLock
            try {
                val modelBytes = try {
                    context.assets.open(MODEL_ASSET_PATH).use { it.readBytes() }
                } catch (_: Exception) {
                    val externalModel = File(context.getExternalFilesDir(null), "models/mobileclip_s2.onnx")
                    if (externalModel.exists()) externalModel.readBytes() else null
                }

                if (modelBytes != null) {
                    ortEnvironment = OrtEnvironment.getEnvironment()
                    val sessionOptions = OrtSession.SessionOptions().apply {
                        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                        setIntraOpNumThreads(2)
                    }
                    ortSession = ortEnvironment?.createSession(modelBytes, sessionOptions)
                }
            } catch (_: Exception) {
            } finally {
                isLoaded = true
            }
        }
    }

    suspend fun embedImage(imageFile: File): FloatArray = withContext(Dispatchers.IO) {
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(imageFile.absolutePath, boundsOpts)
        val maxDim = kotlin.math.max(boundsOpts.outWidth, boundsOpts.outHeight)
        if (maxDim <= 0) return@withContext FloatArray(EMBEDDING_DIM)

        var sample = 1
        while (maxDim / (sample * 2) >= IMAGE_SIZE) sample *= 2
        val bitmap = BitmapFactory.decodeFile(
            imageFile.absolutePath,
            BitmapFactory.Options().apply { inSampleSize = sample }
        ) ?: return@withContext FloatArray(EMBEDDING_DIM)
        try {
            embedBitmap(bitmap)
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    suspend fun embedBitmap(bitmap: Bitmap): FloatArray = withContext(Dispatchers.Default) {
        if (!isLoaded) loadModel()

        val cropped = centerCrop(bitmap, IMAGE_SIZE, IMAGE_SIZE)
        val tensorData = try {
            preprocessBitmap(cropped)
        } finally {
            if (cropped !== bitmap && !cropped.isRecycled) cropped.recycle()
        }

        val session = ortSession
        val env = ortEnvironment

        if (session != null && env != null) {
            var tensor: OnnxTensor? = null
            var result: OrtSession.Result? = null
            try {
                val shape = longArrayOf(1, 3, IMAGE_SIZE.toLong(), IMAGE_SIZE.toLong())
                tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(tensorData), shape)

                result = session.run(mapOf("image" to tensor))
                @Suppress("UNCHECKED_CAST")
                val output = result[0].value as Array<FloatArray>
                return@withContext normalize(output[0])
            } catch (_: Exception) {
                // fallback
            } finally {
                try { result?.close() } catch (_: Exception) {}
                try { tensor?.close() } catch (_: Exception) {}
            }
        }

        generateFallbackVisualEmbedding(bitmap)
    }

    /**
     * Center crops the bitmap to targetWidth x targetHeight safely guarding against float rounding.
     */
    fun centerCrop(src: Bitmap, targetWidth: Int, targetHeight: Int): Bitmap {
        val width = src.width.coerceAtLeast(1)
        val height = src.height.coerceAtLeast(1)

        val scale = kotlin.math.max(targetWidth.toFloat() / width, targetHeight.toFloat() / height)
        val scaledWidth = kotlin.math.ceil((scale * width).toDouble()).toInt().coerceAtLeast(targetWidth)
        val scaledHeight = kotlin.math.ceil((scale * height).toDouble()).toInt().coerceAtLeast(targetHeight)

        val left = ((scaledWidth - targetWidth) / 2).coerceIn(0, scaledWidth - targetWidth)
        val top = ((scaledHeight - targetHeight) / 2).coerceIn(0, scaledHeight - targetHeight)

        val scaledBitmap = Bitmap.createScaledBitmap(src, scaledWidth, scaledHeight, true)
        return try {
            Bitmap.createBitmap(scaledBitmap, left, top, targetWidth, targetHeight)
        } finally {
            if (scaledBitmap !== src && !scaledBitmap.isRecycled) scaledBitmap.recycle()
        }
    }

    fun preprocessBitmap(bitmap: Bitmap): FloatArray {
        val pixels = IntArray(IMAGE_SIZE * IMAGE_SIZE)
        bitmap.getPixels(pixels, 0, IMAGE_SIZE, 0, 0, IMAGE_SIZE, IMAGE_SIZE)

        val totalPixels = IMAGE_SIZE * IMAGE_SIZE
        val nchw = FloatArray(3 * totalPixels)

        val gOffset = totalPixels
        val bOffset = 2 * totalPixels

        for (i in 0 until totalPixels) {
            val pixel = pixels[i]
            val r = ((pixel shr 16) and 0xFF) / 255.0f
            val g = ((pixel shr 8) and 0xFF) / 255.0f
            val b = (pixel and 0xFF) / 255.0f

            nchw[i] = (r - MEAN[0]) / STD[0]
            nchw[gOffset + i] = (g - MEAN[1]) / STD[1]
            nchw[bOffset + i] = (b - MEAN[2]) / STD[2]
        }

        return nchw
    }

    fun generateFallbackVisualEmbedding(bitmap: Bitmap): FloatArray {
        val vector = FloatArray(EMBEDDING_DIM)
        val width = bitmap.width
        val height = bitmap.height
        val stepX = (width / 13).coerceAtLeast(1)
        val stepY = (height / 13).coerceAtLeast(1)

        var idx = 0
        outer@ for (y in 0 until height step stepY) {
            for (x in 0 until width step stepX) {
                if (idx > EMBEDDING_DIM - 3) break@outer
                val pixel = bitmap.getPixel(x, y)
                vector[idx++] = ((pixel shr 16) and 0xFF) / 255f
                vector[idx++] = ((pixel shr 8) and 0xFF) / 255f
                vector[idx++] = (pixel and 0xFF) / 255f
            }
        }

        return normalize(vector)
    }

    fun cosineSimilarity(v1: FloatArray, v2: FloatArray): Float {
        if (v1.size != v2.size || v1.isEmpty()) return 0f
        var dot = 0f
        var norm1 = 0f
        var norm2 = 0f
        for (i in v1.indices) {
            dot += v1[i] * v2[i]
            norm1 += v1[i] * v1[i]
            norm2 += v2[i] * v2[i]
        }
        val denom = sqrt(norm1) * sqrt(norm2)
        return if (denom > 0f) dot / denom else 0f
    }

    private fun normalize(v: FloatArray): FloatArray {
        var sumSquares = 0f
        for (f in v) sumSquares += f * f
        val norm = sqrt(sumSquares)
        if (norm <= 0f) return v
        val out = FloatArray(v.size)
        for (i in v.indices) out[i] = v[i] / norm
        return out
    }

    fun unload() {
        try { ortSession?.close() } catch (_: Exception) {}
        ortSession = null
        // Never close shared OrtEnvironment singleton
        isLoaded = false
    }
}
