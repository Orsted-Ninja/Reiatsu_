package com.storagesense.app.ai.llm

import android.app.ActivityManager
import android.content.Context
import android.os.Environment
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class OnDeviceLlmEngine @Inject constructor(
    @ApplicationContext private val context: Context
) {
    @Volatile private var llmInference: LlmInference? = null
    @Volatile private var activeModelPath: String? = null
    private val mutex = Mutex()
    private val engineLock = Any()
    private val lifecycleScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var idleUnloadJob: Job? = null

    private val prefs by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    companion object {
        const val MAX_TOKENS = 2048
        const val IDLE_UNLOAD_DELAY_MS = 60_000L
        const val PREFS_NAME = "storagesense_prefs"
        const val PREF_USE_GEMMA_LLM = "use_gemma_llm"

        val CANDIDATE_FILENAMES = listOf(
            "gemma-2b-it-gpu-int4.bin",
            "gemma-2b-it-cpu-int4.bin",
            "gemma-2b-it.bin",
            "gemma-2b.bin",
            "gemma.bin",
            "gemma2.bin",
            "gemma-2b-it.task",
            "gemma-4-e2b-it.litertlm",
            "gemma4e2b.litertlm",
            "gemma4-e2b-q4.litertlm",
            "gemma-4-text-only.litertlm",
            "gemma4-e4b-q4.litertlm",
            "gemma4e4b.litertlm",
            "gemma4e2b.bin"
        )
    }

    fun findAllModelCandidates(): List<File> {
        val candidateDirs = mutableListOf<File>()
        try {
            val external = Environment.getExternalStorageDirectory()
            if (external != null && external.exists()) {
                candidateDirs.add(File(external, "StorageSense/models"))
                candidateDirs.add(File(external, "Download/models"))
                candidateDirs.add(File(external, "Download"))
                candidateDirs.add(File(external, "Documents/models"))
                candidateDirs.add(File(external, "StorageSense"))
            }
        } catch (_: Exception) {}

        context.getExternalFilesDir("models")?.let { candidateDirs.add(it) }
        context.getExternalFilesDir(null)?.let { candidateDirs.add(it) }
        candidateDirs.add(File(context.filesDir, "models"))
        candidateDirs.add(File("/data/local/tmp"))

        val found = mutableListOf<File>()
        // 1. Prioritized candidate filenames (Gemma 4 E2B first as Primary, then INT4 as Secondary)
        for (filename in CANDIDATE_FILENAMES) {
            for (dir in candidateDirs) {
                if (!dir.exists() || !dir.isDirectory) continue
                val f = File(dir, filename)
                if (f.exists() && f.length() > 10_000_000L && !found.any { it.absolutePath == f.absolutePath }) {
                    found.add(f)
                }
            }
        }

        // 2. Dynamic discovery for any other models
        for (dir in candidateDirs) {
            if (!dir.exists() || !dir.isDirectory) continue
            val dynamicMatches = dir.listFiles { _, name ->
                val lower = name.lowercase()
                (lower.endsWith(".litertlm") || lower.endsWith(".bin") || lower.endsWith(".task")) &&
                        (lower.contains("gemma") || lower.contains("llm") || lower.contains("model"))
            }
            dynamicMatches?.filter { it.length() > 50_000_000L }?.forEach { f ->
                if (!found.any { it.absolutePath == f.absolutePath }) {
                    found.add(f)
                }
            }
        }

        return found
    }

    /**
     * Searches standard on-device directories for the highest priority Gemma model binary.
     * Follows plan_project.md path: /sdcard/StorageSense/models/
     */
    fun findOnDeviceModelFile(): File? {
        return findAllModelCandidates().firstOrNull()
    }

    /**
     * Lite Architecture default: false so normal/budget phones never allocate ~1.3-1.8 GB
     * unless the user explicitly enables Generative Gemma LLM summaries in Settings.
     */
    fun isGemmaEnabledByUser(): Boolean {
        return prefs.getBoolean(PREF_USE_GEMMA_LLM, false)
    }

    fun setGemmaEnabledByUser(enabled: Boolean) {
        prefs.edit().putBoolean(PREF_USE_GEMMA_LLM, enabled).apply()
        if (!enabled) {
            unload()
        }
    }

    fun getDeviceTotalRamGb(): Float {
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val info = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(info)
            info.totalMem / (1024f * 1024f * 1024f)
        } catch (_: Exception) {
            0f
        }
    }

    private fun scheduleIdleUnload() {
        idleUnloadJob?.cancel()
        idleUnloadJob = lifecycleScope.launch {
            delay(IDLE_UNLOAD_DELAY_MS)
            unload()
        }
    }

    fun isModelAvailable(): Boolean {
        return activeModelPath != null || findOnDeviceModelFile() != null
    }

    fun getDetectedModelName(): String? {
        val path = activeModelPath ?: findOnDeviceModelFile()?.absolutePath ?: return null
        return File(path).name
    }

    fun getDetectedModelPath(): String? {
        return activeModelPath ?: findOnDeviceModelFile()?.absolutePath
    }

    suspend fun initialize(): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (llmInference != null) return@withContext true

            try {
                val candidates = findAllModelCandidates()
                if (candidates.isEmpty()) {
                    android.util.Log.w("OnDeviceLlmEngine", "No Gemma model files found on device.")
                    return@withContext false
                }

                for (modelFile in candidates) {
                    android.util.Log.i("OnDeviceLlmEngine", "Attempting MediaPipe LLM load: ${modelFile.name} (${modelFile.length()} bytes)")

                    try {
                        val loadedInference = try {
                            val gpuOptions = LlmInference.LlmInferenceOptions.builder()
                                .setModelPath(modelFile.absolutePath)
                                .setMaxTokens(MAX_TOKENS)
                                .setPreferredBackend(LlmInference.Backend.GPU)
                                .build()
                            LlmInference.createFromOptions(context, gpuOptions)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (gpuEx: Throwable) {
                            android.util.Log.w("OnDeviceLlmEngine", "GPU backend failed for ${modelFile.name} (${gpuEx.message}), trying CPU...")
                            val cpuOptions = LlmInference.LlmInferenceOptions.builder()
                                .setModelPath(modelFile.absolutePath)
                                .setMaxTokens(MAX_TOKENS)
                                .setPreferredBackend(LlmInference.Backend.CPU)
                                .build()
                            LlmInference.createFromOptions(context, cpuOptions)
                        }

                        synchronized(engineLock) {
                            llmInference = loadedInference
                            activeModelPath = modelFile.absolutePath
                        }
                        scheduleIdleUnload()
                        android.util.Log.i("OnDeviceLlmEngine", "MediaPipe LLM initialized successfully with ${modelFile.name}!")
                        return@withContext true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        android.util.Log.w("OnDeviceLlmEngine", "Model ${modelFile.name} failed: ${e.message}. Trying next candidate...")
                    }
                }

                false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                android.util.Log.e("OnDeviceLlmEngine", "Failed to initialize LLM: ${e.message}", e)
                false
            }
        }
    }

    /**
     * Generates on-device LLM response while preserving closing turn markers on truncation.
     */
    fun streamGenerate(prompt: String): Flow<String> = callbackFlow {
        idleUnloadJob?.cancel()
        if (!isGemmaEnabledByUser()) {
            close()
            return@callbackFlow
        }
        val ready = if (llmInference == null) initialize() else true
        val inference = synchronized(engineLock) { llmInference }

        if (!ready || inference == null) {
            android.util.Log.w("OnDeviceLlmEngine", "LLM inference engine not ready (ready=$ready, inference=$inference)")
            close()
            return@callbackFlow
        }

        try {
            val safePrompt = truncatePreservingTurnSuffix(prompt, maxChars = 5500)
            val future = inference.generateResponseAsync(safePrompt) { partialResponse, done ->
                if (!partialResponse.isNullOrEmpty()) {
                    trySend(partialResponse)
                }
                if (done) {
                    close()
                }
            }
            awaitClose {
                try {
                    future.cancel(true)
                } catch (_: Exception) {}
                scheduleIdleUnload()
            }
        } catch (e: Throwable) {
            scheduleIdleUnload()
            close(e)
        }
    }.flowOn(Dispatchers.Default)

    private fun truncatePreservingTurnSuffix(prompt: String, maxChars: Int): String {
        if (prompt.length <= maxChars) return prompt
        val gemma2Suffix = "<end_of_turn>\n<start_of_turn>model\n"
        val gemma4Suffix = "<turn|>\n<|turn>model\n"
        val suffix = when {
            prompt.endsWith(gemma2Suffix) -> gemma2Suffix
            prompt.endsWith(gemma4Suffix) -> gemma4Suffix
            else -> ""
        }
        val bodyLimit = (maxChars - suffix.length).coerceAtLeast(100)
        return prompt.take(bodyLimit) + suffix
    }

    fun unload() {
        idleUnloadJob?.cancel()
        idleUnloadJob = null
        synchronized(engineLock) {
            try {
                llmInference?.close()
            } catch (_: Exception) {}
            llmInference = null
            activeModelPath = null
        }
    }
}
