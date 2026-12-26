package com.storagesense.app.ai.embedding

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.LongBuffer
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.sqrt

@Singleton
class TextEmbeddingModel @Inject constructor(
    @ApplicationContext private val context: Context
) {
    companion object {
        const val EMBEDDING_DIM = 384
        const val MODEL_ASSET_PATH = "models/minilm_int8.onnx"
        const val VOCAB_ASSET_PATH = "tokenizer/vocab.txt"
        private val TOKEN_SPLIT_REGEX = Regex("[^a-zA-Z0-9]+")
    }

    private val loadMutex = Mutex()
    @Volatile private var ortEnvironment: OrtEnvironment? = null
    @Volatile private var ortSession: OrtSession? = null
    @Volatile private var tokenizer: WordPieceTokenizer? = null
    @Volatile private var isModelLoaded = false

    suspend fun loadModel() = withContext(Dispatchers.IO) {
        if (isModelLoaded) return@withContext
        loadMutex.withLock {
            if (isModelLoaded) return@withLock
            try {
                val vocabStream = try {
                    context.assets.open(VOCAB_ASSET_PATH)
                } catch (_: Exception) {
                    null
                }

                tokenizer = if (vocabStream != null) {
                    WordPieceTokenizer.loadFromStream(vocabStream)
                } else {
                    WordPieceTokenizer.createFallbackTokenizer()
                }

                val modelBytes = try {
                    context.assets.open(MODEL_ASSET_PATH).use { it.readBytes() }
                } catch (_: Exception) {
                    val externalModel = File(context.getExternalFilesDir(null), "models/minilm_int8.onnx")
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
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Uses deterministic fallback
            } finally {
                isModelLoaded = true
            }
        }
    }

    val isNeuralOnnxActive: Boolean
        get() = ortSession != null

    suspend fun embed(text: String): FloatArray = withContext(Dispatchers.Default) {
        if (!isModelLoaded) loadModel()

        val tok = tokenizer ?: WordPieceTokenizer.createFallbackTokenizer()
        // Use tight dynamic sequence length (min 8) instead of fixed 128 to make attention O(L^2) much faster
        val tokenized = tok.tokenize(text, dynamicPad = true)

        val session = ortSession
        val env = ortEnvironment

        if (session != null && env != null) {
            var inputIdsTensor: OnnxTensor? = null
            var attentionMaskTensor: OnnxTensor? = null
            var tokenTypeIdsTensor: OnnxTensor? = null
            var result: OrtSession.Result? = null
            try {
                val inputShape = longArrayOf(1, tokenized.inputIds.size.toLong())

                inputIdsTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(tokenized.inputIds), inputShape)
                attentionMaskTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(tokenized.attentionMask), inputShape)

                val inputs = HashMap<String, OnnxTensor>(3)
                inputs["input_ids"] = inputIdsTensor
                inputs["attention_mask"] = attentionMaskTensor
                if (session.inputNames.contains("token_type_ids")) {
                    tokenTypeIdsTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(tokenized.tokenTypeIds), inputShape)
                    inputs["token_type_ids"] = tokenTypeIdsTensor
                }

                result = session.run(inputs)
                @Suppress("UNCHECKED_CAST")
                val output = result[0].value as Array<Array<FloatArray>>
                val tokenEmbeddings = output[0]

                val pooled = FloatArray(EMBEDDING_DIM)
                var validTokens = 0
                for (i in tokenized.attentionMask.indices) {
                    if (tokenized.attentionMask[i] == 1L) {
                        validTokens++
                        val vec = tokenEmbeddings[i]
                        for (d in 0 until EMBEDDING_DIM) {
                            pooled[d] += vec[d]
                        }
                    }
                }

                if (validTokens > 0) {
                    for (d in 0 until EMBEDDING_DIM) {
                        pooled[d] /= validTokens
                    }
                }

                return@withContext normalize(pooled)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Fall back to deterministic word hash embedding
            } finally {
                try { result?.close() } catch (_: Exception) {}
                try { inputIdsTensor?.close() } catch (_: Exception) {}
                try { attentionMaskTensor?.close() } catch (_: Exception) {}
                try { tokenTypeIdsTensor?.close() } catch (_: Exception) {}
            }
        }

        generateFallbackEmbedding(text)
    }

    /**
     * Deterministic, semantic-preserving hash embedding fallback when ONNX binary is absent.
     */
    fun generateFallbackEmbedding(text: String): FloatArray {
        val vector = FloatArray(EMBEDDING_DIM)
        val tokens = text.lowercase().split(TOKEN_SPLIT_REGEX).filter { it.isNotBlank() }

        if (tokens.isEmpty()) return vector

        for (token in tokens) {
            val hash1 = token.hashCode()
            val hash2 = token.reversed().hashCode()
            val idx1 = kotlin.math.abs(hash1 % EMBEDDING_DIM)
            val idx2 = kotlin.math.abs(hash2 % EMBEDDING_DIM)
            val weight = 1.0f / sqrt(token.length.toFloat())

            vector[idx1] += weight
            vector[idx2] += weight * 0.5f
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

    fun normalize(v: FloatArray): FloatArray {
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
        // Never close process-wide OrtEnvironment singleton (shared with FaceEmbeddingEngine)
        isModelLoaded = false
    }
}
