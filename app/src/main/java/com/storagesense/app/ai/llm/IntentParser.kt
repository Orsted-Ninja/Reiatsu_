package com.storagesense.app.ai.llm

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.storagesense.app.domain.model.FileCategory
import com.storagesense.app.domain.model.KeepStrategy
import com.storagesense.app.domain.model.StorageIntent
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class IntentParser @Inject constructor(
    private val gson: Gson,
    private val llmEngine: OnDeviceLlmEngine? = null
) {
    companion object {
        private val SUMMARY_PREFIX_REGEX = Regex("(?i)^(summarize|summary of|give me a summary of|tell me about|briefly explain)\\s+(all\\s+)?(my\\s+)?")
        private val SIZE_FILTER_REGEX = Regex("(larger|bigger|greater|>|over)\\s+(than\\s+)?(\\d+(\\.\\d+)?\\s*(gb|mb))", RegexOption.IGNORE_CASE)
        private val CLEANUP_INTENT_REGEX = Regex("\\b(clean\\s*up|cleanup|free\\s+up|clear\\s+space)\\b|^clean\\b|\\bclean\\s+(cache|junk|storage|trash|files)\\b", RegexOption.IGNORE_CASE)
        private val DEDUP_INTENT_REGEX = Regex("\\b(dedup|deduplicate|dupes?)\\b|^(find|show|remove|delete|detect)\\s+(all\\s+)?duplicates?\\b|\\bduplicate\\s+(files|photos|videos|images|docs)\\b", RegexOption.IGNORE_CASE)
        private val DELETE_CLEAN_REGEX = Regex("(?i)^(delete|remove|trash)\\s+")
        private val DEDUP_STRIP_REGEX = Regex("(?i)(remove|find|delete|show|detect)\\s+(all\\s+)?(duplicate[s]?|dupe[s]?)\\s*(of|in)?")
        private val SEARCH_PREFIX_REGEX = Regex("(?i)^(find|search|show|get|list|locate|display|what is|what are|where is|tell me|give me)\\s+(all\\s+)?(my\\s+)?")
        private val SIZE_UNIT_REGEX = Regex("(\\d+(\\.\\d+)?)\\s*(gb|mb|kb)", RegexOption.IGNORE_CASE)
    }

    /**
     * Parses natural language user input into a strongly-typed StorageIntent.
     * Uses deterministic fast-paths for instant response, and Gemma on-device LLM only when enabled.
     */
    suspend fun parse(userInput: String, useLlm: Boolean = true): StorageIntent {
        val raw = userInput.trim()
        val lower = raw.lowercase()

        // 0. Fast-path Undo & Safety Help Queries
        if (lower.contains("how to undo") || lower.contains("how do i undo") ||
            lower.contains("how can i undo") || lower.contains("how to restore")) {
            return StorageIntent.Help(topic = "undo")
        }

        if (lower == "undo" || lower.startsWith("undo ") || lower.contains("undo deletion") ||
            lower.contains("undo last") || lower.contains("restore last") || lower == "restore" ||
            lower == "revert") {
            return StorageIntent.Undo(query = raw)
        }

        // Fast path for explicit JSON
        if (raw.startsWith("{") && raw.endsWith("}")) {
            tryParseJson(raw)?.let { return it }
        }

        // 0.2 Document / Notes Summarization Fast-path
        if (lower.startsWith("summarize") || lower.startsWith("summary of") || lower.contains("give me a summary") || lower.contains("briefly explain")) {
            val query = raw.replace(SUMMARY_PREFIX_REGEX, "").trim()
            if (query.isNotEmpty() && !lower.contains("storage") && !lower.contains("space")) {
                return StorageIntent.Summarize(query = query)
            }
        }

        // 0.5 Destructive / Action Fast-Paths MUST run before folder/app filters (e.g. "delete whatsapp videos")
        if (DEDUP_INTENT_REGEX.containsMatchIn(lower)) {
            val cleanQuery = raw.replace(DEDUP_STRIP_REGEX, "").trim()
            return StorageIntent.Deduplicate(targetQuery = cleanQuery.ifEmpty { null })
        }

        if (CLEANUP_INTENT_REGEX.containsMatchIn(lower)) {
            val targetBytes = parseBytes(raw) ?: (5L * 1024L * 1024L * 1024L)
            return StorageIntent.Cleanup(targetBytes = targetBytes)
        }

        if (lower.startsWith("delete ") || lower.startsWith("remove ") || lower.startsWith("trash ")) {
            val query = raw.replace(DELETE_CLEAN_REGEX, "").trim()
            return StorageIntent.Delete(query = query, permanent = false)
        }

        // 1. Storage Audit & Space Breakdown
        if (lower.contains("taking up space") || lower.contains("storage space") ||
            lower.contains("storage stats") || lower.contains("storage breakdown") ||
            lower.contains("storage overview") || lower == "storage" || lower == "stats") {
            return StorageIntent.Audit(showLargest = true)
        }

        // 2. Largest / Sized files queries (preserving media category if present)
        val detectedCategory = when {
            lower.contains("video") -> FileCategory.VIDEO
            lower.contains("photo") || lower.contains("picture") || lower.contains("image") -> FileCategory.IMAGE_PHOTO
            lower.contains("pdf") -> FileCategory.DOCUMENT_PDF
            lower.contains("audio") || lower.contains("music") -> FileCategory.AUDIO
            else -> null
        }

        if (lower.contains("largest") || lower.contains("biggest") ||
            lower.contains("heavy files") || lower.contains("large files") || lower.contains("top files")) {
            val title = if (detectedCategory != null) "Largest ${detectedCategory.name.replace('_', ' ')} files" else "Largest files on your device"
            return StorageIntent.Filter(category = detectedCategory, minSizeBytes = 0L, label = title)
        }

        val sizeMatch = SIZE_FILTER_REGEX.find(lower)
        if (sizeMatch != null) {
            val bytes = parseBytes(sizeMatch.value)
            if (bytes != null) {
                return StorageIntent.Filter(category = detectedCategory, minSizeBytes = bytes, label = "Files ${sizeMatch.value}")
            }
        }

        // 3. WhatsApp & Messaging Specific Queries
        if (lower.contains("whatsapp") || lower.contains("whats app")) {
            val cat = when {
                lower.contains("pdf") || lower.contains("document") || lower.contains("doc") -> FileCategory.DOCUMENT_PDF
                lower.contains("video") -> FileCategory.VIDEO
                lower.contains("photo") || lower.contains("picture") || lower.contains("image") -> FileCategory.IMAGE_PHOTO
                else -> null
            }
            val title = if (cat != null) "WhatsApp ${cat.name.replace('_', ' ')}" else "WhatsApp Media & Files"
            return StorageIntent.Filter(folderKeyword = "whatsapp", category = cat, label = title)
        }

        if (lower.contains("telegram")) {
            return StorageIntent.Filter(folderKeyword = "telegram", label = "Telegram Downloads & Media")
        }

        if (lower.contains("inspect archive") || lower == "archives") {
            return StorageIntent.Filter(category = FileCategory.ARCHIVE, label = "Archive Files (.zip, .rar, .7z)")
        }

        // 4. Optional On-Device Gemma LLM only when explicitly enabled
        if (useLlm && llmEngine != null && llmEngine.isGemmaEnabledByUser() && llmEngine.isModelAvailable()) {
            val prompt = """
You are the StorageSense intent classifier. The user wants to manage their Android files.
Analyze this input: "$raw"
Output ONLY a valid JSON object with an "action" and "query" or other parameters. No markdown formatting or explanation.

Actions:
- SEARCH: User wants to find files or answers from files -> {"action": "SEARCH", "query": "aadhar number", "is_image": false}
- DEDUPLICATE: User wants to find/remove duplicates -> {"action": "DEDUPLICATE", "query": "downloads"}
- CLEANUP: User wants to free up space -> {"action": "CLEANUP", "target_gb": 2.0}
- DELETE: User wants to delete something specific -> {"action": "DELETE", "query": "old assignments"}
- SUMMARIZE: User asks to summarize a document -> {"action": "SUMMARIZE", "query": "deep learning notes"}
- UNDO: User wants to reverse a deletion -> {"action": "UNDO", "query": ""}
- AUDIT: User asks for storage overview -> {"action": "AUDIT", "query": ""}

Output JSON:
""".trimIndent()

            var jsonResponse = ""
            try {
                llmEngine.streamGenerate(prompt).collect { chunk ->
                    jsonResponse += chunk
                }
                val startIdx = jsonResponse.indexOf('{')
                val endIdx = jsonResponse.lastIndexOf('}')
                val cleanJson = if (startIdx != -1 && endIdx > startIdx) {
                    jsonResponse.substring(startIdx, endIdx + 1)
                } else {
                    jsonResponse.replace("```json", "").replace("```", "").trim()
                }
                tryParseJson(cleanJson)?.let { return it }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                // Fallback to pattern matching
            }
        }

        // 5. Clean search query prefix fallback
        val cleanQuery = raw.replace(SEARCH_PREFIX_REGEX, "").trim()
        return StorageIntent.Search(query = cleanQuery.ifEmpty { raw })
    }

    private fun tryParseJson(jsonStr: String): StorageIntent? {
        return try {
            val obj = gson.fromJson(jsonStr, JsonObject::class.java) ?: return null
            val action = obj.get("action")?.takeIf { !it.isJsonNull }?.asString?.uppercase() ?: "SEARCH"
            val query = obj.get("query")?.takeIf { !it.isJsonNull }?.asString ?: ""

            when (action) {
                "SEARCH" -> {
                    val isImage = obj.get("is_image")?.takeIf { !it.isJsonNull }?.asBoolean ?: false
                    StorageIntent.Search(query = query, isImageSearch = isImage)
                }
                "DEDUPLICATE" -> StorageIntent.Deduplicate(targetQuery = query.ifEmpty { null })
                "CLEANUP" -> {
                    val gb = obj.get("target_gb")?.takeIf { !it.isJsonNull }?.asFloat ?: 5.0f
                    val targetBytes = (gb * 1024L * 1024L * 1024L).toLong()
                    StorageIntent.Cleanup(targetBytes = targetBytes)
                }
                "DELETE" -> {
                    val permanent = obj.get("permanent")?.takeIf { !it.isJsonNull }?.asBoolean ?: false
                    StorageIntent.Delete(query = query, permanent = permanent)
                }
                "SUMMARIZE" -> StorageIntent.Summarize(query = query)
                "AUDIT" -> StorageIntent.Audit()
                "UNDO" -> StorageIntent.Undo()
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun parseBytes(text: String): Long? {
        val numMatch = SIZE_UNIT_REGEX.find(text) ?: return null
        val num = numMatch.groupValues[1].toDoubleOrNull() ?: return null
        val unit = numMatch.groupValues[3].uppercase()
        return when (unit) {
            "GB" -> (num * 1024 * 1024 * 1024).toLong()
            "MB" -> (num * 1024 * 1024).toLong()
            "KB" -> (num * 1024).toLong()
            else -> null
        }
    }
}
