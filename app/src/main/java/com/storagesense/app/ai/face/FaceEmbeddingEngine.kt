package com.storagesense.app.ai.face

import android.content.Context
import android.graphics.Bitmap
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.FloatBuffer
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.sqrt

@Singleton
class FaceEmbeddingEngine @Inject constructor(
    @ApplicationContext private val context: Context
) {
    companion object {
        const val MODEL_ASSET_PATH = "models/face_recognition_sface_int8.onnx"
        const val EMBEDDING_DIM = 128
        const val INPUT_SIZE = 112
        private const val TAG = "FaceEmbeddingEngine"
    }

    @Volatile private var env: OrtEnvironment? = null
    @Volatile private var session: OrtSession? = null
    @Volatile private var isInitialized = false

    @Synchronized
    private fun initSession() {
        if (isInitialized) return

        try {
            val modelBytes = try {
                context.assets.open(MODEL_ASSET_PATH).use { it.readBytes() }
            } catch (_: Exception) {
                val externalModel = File("/sdcard/StorageSense/models/face_recognition_sface_int8.onnx")
                if (externalModel.exists()) externalModel.readBytes() else null
            }

            if (modelBytes != null && modelBytes.isNotEmpty()) {
                env = OrtEnvironment.getEnvironment()
                val sessionOptions = OrtSession.SessionOptions().apply {
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    setIntraOpNumThreads(2)
                }
                session = env?.createSession(modelBytes, sessionOptions)
                Log.i(TAG, "OpenCV SFace INT8 Face Model loaded successfully (${modelBytes.size} bytes)")
            } else {
                Log.w(TAG, "Face recognition model not found in assets or external storage")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize FaceEmbeddingEngine: ${e.message}", e)
        } finally {
            isInitialized = true
        }
    }

    suspend fun getEmbedding(faceBitmap: Bitmap): FloatArray? = withContext(Dispatchers.Default) {
        if (!isInitialized) {
            initSession()
        }
        val sess = session ?: return@withContext null
        val environment = env ?: return@withContext null

        var resized: Bitmap? = null
        var inputTensor: OnnxTensor? = null
        var result: OrtSession.Result? = null
        try {
            // OpenCV SFace takes 112x112 BGR pixels in [0.0, 255.0]; mean/scale is inside the graph
            resized = if (faceBitmap.width == INPUT_SIZE && faceBitmap.height == INPUT_SIZE) {
                faceBitmap
            } else {
                Bitmap.createScaledBitmap(faceBitmap, INPUT_SIZE, INPUT_SIZE, true)
            }

            val planeSize = INPUT_SIZE * INPUT_SIZE
            val floatArray = FloatArray(3 * planeSize)
            val pixels = IntArray(planeSize)
            resized.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)

            for (idx in 0 until planeSize) {
                val pixel = pixels[idx]
                floatArray[idx] = (pixel and 0xFF).toFloat()
                floatArray[planeSize + idx] = ((pixel shr 8) and 0xFF).toFloat()
                floatArray[2 * planeSize + idx] = ((pixel shr 16) and 0xFF).toFloat()
            }

            val inputName = sess.inputNames.iterator().next()
            inputTensor = OnnxTensor.createTensor(
                environment,
                FloatBuffer.wrap(floatArray),
                longArrayOf(1, 3, INPUT_SIZE.toLong(), INPUT_SIZE.toLong())
            )

            result = sess.run(mapOf(inputName to inputTensor))
            val rawOutput = result.get(0).value

            val vector: FloatArray? = when (rawOutput) {
                is Array<*> -> rawOutput.firstOrNull() as? FloatArray
                is FloatArray -> rawOutput
                else -> null
            }

            vector?.let { normalize(it) }
        } catch (e: Exception) {
            Log.e(TAG, "Error generating face embedding: ${e.message}")
            null
        } finally {
            try { result?.close() } catch (_: Exception) {}
            try { inputTensor?.close() } catch (_: Exception) {}
            if (resized != null && resized !== faceBitmap && !resized.isRecycled) {
                resized.recycle()
            }
        }
    }

    private fun normalize(vector: FloatArray): FloatArray {
        var sumSquares = 0.0f
        for (v in vector) sumSquares += v * v
        val norm = sqrt(sumSquares.toDouble()).toFloat()
        if (norm > 0f) {
            for (i in vector.indices) {
                vector[i] /= norm
            }
        }
        return vector
    }
}
