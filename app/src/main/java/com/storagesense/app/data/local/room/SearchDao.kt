package com.storagesense.app.data.local.room

import android.database.Cursor
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

data class FtsMatch(
    val fileId: Long,
    val filename: String,
    val snippet: String,
    val bm25Score: Float,
    val pageNumber: Int?
)

data class QueryPlan(
    val tokens: List<String>,
    val topicTokens: List<String>,
    val initialism: String?,
    val ftsAndQuery: String,
    val ftsOrQuery: String?,
    val isNotesQuery: Boolean,
    val isAadharQuery: Boolean,
    val isIdentityQuery: Boolean
)

/**
 * Pure-Kotlin query planner: removes stopwords/container noise, derives general multi-word
 * initialisms dynamically (e.g. "deep learning" -> "dl", "operating system" -> "os") without
 * query-specific hardcodes, and prepares FTS4 match clauses.
 */
object SearchQueryPlanner {
    private val stopWords = setOf(
        "find", "search", "show", "get", "list", "locate", "display",
        "what", "where", "which", "who", "whom", "how", "tell", "me",
        "my", "your", "our", "their", "the", "a", "an", "is", "are",
        "was", "were", "be", "been", "being", "have", "has", "had",
        "do", "does", "did", "can", "could", "should", "would",
        "in", "on", "at", "to", "for", "of", "with", "by", "from",
        "and", "or", "not", "all", "please", "summarize",
        "summary", "give", "about", "details", "info", "information"
    )

    private val genericContainerWords = setOf(
        "file", "files", "document", "documents", "pdf", "image", "copy", "card"
    )

    private val studyMetaWords = setOf(
        "note", "notes", "module", "modules", "unit", "units", "lecture", "lectures",
        "syllabus", "result", "results", "marksheet", "sheet", "paper", "papers"
    )

    private val nonWordInitialismRegexCache = ConcurrentHashMap<String, Regex>()

    fun matchesInitialismBoundary(filename: String, initialism: String): Boolean {
        val regex = nonWordInitialismRegexCache.getOrPut(initialism) {
            Regex("(^|[\\W_])${Regex.escape(initialism)}([\\W_]|$)", RegexOption.IGNORE_CASE)
        }
        return regex.containsMatchIn(filename)
    }

    fun escapeSqlLike(value: String): String {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
    }

    fun buildPlan(rawQuery: String): QueryPlan? {
        val lowerRaw = rawQuery.lowercase()
        val isNotesQuery = lowerRaw.contains("note") || lowerRaw.contains("module") ||
            lowerRaw.contains("lecture") || lowerRaw.contains("unit") || lowerRaw.contains("syllabus")
        val isAadharQuery = lowerRaw.contains("aadhar") || lowerRaw.contains("aadhaar")
        val isIdentityQuery = isAadharQuery || Regex("\\bpan\\b").containsMatchIn(lowerRaw) ||
            lowerRaw.contains("passport") || lowerRaw.contains("voter") ||
            lowerRaw.contains("license") || lowerRaw.contains("licence")

        val clean = rawQuery.replace(Regex("[^\\p{L}\\p{Nd}\\s]"), " ").trim()
        val allTokens = clean.split(Regex("\\s+")).filter { it.isNotBlank() }
        val filtered = allTokens.filter { it.lowercase() !in stopWords }
        val tokens = if (filtered.isNotEmpty()) filtered else allTokens
        if (tokens.isEmpty()) return null

        val coreTokens = tokens.filter { it.lowercase() !in genericContainerWords }
        val searchTokens = if (coreTokens.isNotEmpty()) coreTokens else tokens

        // Derive a general initialism when 2..4 multi-letter subject tokens exist
        val topicTokens = searchTokens.filter { it.length >= 2 && it.lowercase() !in studyMetaWords }
        val initialism = if (topicTokens.size in 2..4 && topicTokens.all { it.first().isLetter() }) {
            topicTokens.joinToString("") { it.first().lowercase() }
        } else {
            null
        }

        // Match exact un-wildcarded initialism token ONLY (never initialism*, preventing ri* -> "rights")
        val topicParts = if (initialism != null) {
            listOf("(${topicTokens.joinToString(" ") { "${it.lowercase()}*" }} OR $initialism)")
        } else {
            topicTokens.map { t ->
                val lower = t.lowercase()
                if (lower == "aadhar" || lower == "aadhaar") "(aadhar* OR aadhaar*)" else "$lower*"
            }
        }

        val metaParts = searchTokens
            .filter { it.lowercase() in studyMetaWords || it.length < 2 }
            .map { t ->
                val lower = t.lowercase()
                if (isNotesQuery && (lower == "note" || lower == "notes")) {
                    "(note* OR mod* OR module* OR unit* OR lecture*)"
                } else {
                    "$lower*"
                }
            }

        val ftsParts = (topicParts + metaParts).ifEmpty { searchTokens.map { "${it.lowercase()}*" } }
        val orTerms = searchTokens.map { t ->
            val lower = t.lowercase()
            if (lower == "aadhar" || lower == "aadhaar") "(aadhar* OR aadhaar*)" else "$lower*"
        }

        return QueryPlan(
            tokens = searchTokens,
            topicTokens = topicTokens,
            initialism = initialism,
            ftsAndQuery = ftsParts.joinToString(" "),
            ftsOrQuery = if (orTerms.size > 1) orTerms.distinct().joinToString(" OR ") else null,
            isNotesQuery = isNotesQuery,
            isAadharQuery = isAadharQuery,
            isIdentityQuery = isIdentityQuery
        )
    }
}

@Singleton
class SearchDao @Inject constructor(
    private val database: StorageSenseDatabase
) {
    private val db: SupportSQLiteDatabase
        get() = database.openHelper.writableDatabase

    suspend fun indexDocumentText(fileId: Long, filename: String, textChunks: List<String>) = withContext(Dispatchers.IO) {
        val writableDb = db
        writableDb.beginTransaction()
        try {
            writableDb.execSQL("DELETE FROM file_fts WHERE file_id = ?", arrayOf(fileId.toString()))

            for ((index, chunk) in textChunks.withIndex()) {
                writableDb.execSQL(
                    "INSERT INTO file_fts (file_id, filename, content, page_number) VALUES (?, ?, ?, ?)",
                    arrayOf(fileId.toString(), filename, chunk, (index + 1).toString())
                )
            }
            writableDb.setTransactionSuccessful()
        } finally {
            writableDb.endTransaction()
        }
    }

    suspend fun indexBatchFilenames(items: List<Pair<Long, String>>) = withContext(Dispatchers.IO) {
        if (items.isEmpty()) return@withContext
        val writableDb = db
        val existingIds = HashSet<String>(items.size)
        for (chunk in items.map { it.first.toString() }.distinct().chunked(400)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val cursor = writableDb.query(
                "SELECT DISTINCT file_id FROM file_fts WHERE file_id IN ($placeholders)",
                chunk.toTypedArray()
            )
            cursor.use {
                while (it.moveToNext()) {
                    it.getString(0)?.let { id -> existingIds.add(id) }
                }
            }
        }

        val toInsert = items.filter { it.first.toString() !in existingIds }
        if (toInsert.isEmpty()) return@withContext

        writableDb.beginTransaction()
        try {
            val stmt = writableDb.compileStatement(
                "INSERT INTO file_fts (file_id, filename, content, page_number) VALUES (?, ?, '', '1')"
            )
            for ((fileId, filename) in toInsert) {
                stmt.bindString(1, fileId.toString())
                stmt.bindString(2, filename)
                stmt.executeInsert()
            }
            stmt.close()
            writableDb.setTransactionSuccessful()
        } finally {
            writableDb.endTransaction()
        }
    }

    suspend fun batchIndexFilenames(items: List<Pair<Long, String>>) = indexBatchFilenames(items)

    suspend fun indexImageOcr(fileId: Long, filename: String, ocrText: String) = withContext(Dispatchers.IO) {
        val writableDb = db
        writableDb.beginTransaction()
        try {
            writableDb.execSQL("DELETE FROM file_fts WHERE file_id = ?", arrayOf(fileId.toString()))
            writableDb.execSQL(
                "INSERT INTO file_fts (file_id, filename, content, page_number) VALUES (?, ?, ?, ?)",
                arrayOf(fileId.toString(), filename, ocrText, "1")
            )
            writableDb.setTransactionSuccessful()
        } finally {
            writableDb.endTransaction()
        }
    }

    suspend fun removeIndicesForFile(fileId: Long) = withContext(Dispatchers.IO) {
        db.execSQL("DELETE FROM file_fts WHERE file_id = ?", arrayOf(fileId.toString()))
    }

    suspend fun cleanupOrphanFts() = withContext(Dispatchers.IO) {
        try {
            db.execSQL("DELETE FROM file_fts WHERE CAST(file_id AS INTEGER) NOT IN (SELECT id FROM file_metadata)")
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    @Volatile
    private var cachedTotalDocs: Long = 0L

    @Volatile
    private var lastDocCountTimestamp: Long = 0L

    private fun getTotalDocCount(): Long {
        val now = System.currentTimeMillis()
        if (cachedTotalDocs > 0 && (now - lastDocCountTimestamp) < 30_000L) {
            return cachedTotalDocs
        }
        return try {
            val cursor = db.query("SELECT count(*) FROM file_fts", emptyArray())
            cursor.use {
                if (it.moveToFirst()) {
                    cachedTotalDocs = it.getLong(0).coerceAtLeast(1L)
                    lastDocCountTimestamp = now
                }
            }
            cachedTotalDocs.coerceAtLeast(1L)
        } catch (e: Exception) {
            cachedTotalDocs.coerceAtLeast(100L)
        }
    }

    suspend fun searchBm25(rawQuery: String, limit: Int = 50): List<FtsMatch> = withContext(Dispatchers.IO) {
        val resultsMap = mutableMapOf<Long, FtsMatch>()
        val plan = SearchQueryPlanner.buildPlan(rawQuery) ?: return@withContext emptyList()
        val searchTokens = plan.tokens
        val isNotesQuery = plan.isNotesQuery
        val isAadharQuery = plan.isAadharQuery
        val isIdentityQuery = plan.isIdentityQuery
        val initialism = plan.initialism

        // Stage 0: Direct exact or prefix filename match
        try {
            val trimmedRaw = rawQuery.trim().lowercase()
            val queryWithoutExt = trimmedRaw.substringBeforeLast(".")
            if (queryWithoutExt.isNotBlank()) {
                val escRaw = SearchQueryPlanner.escapeSqlLike(trimmedRaw)
                val escBase = SearchQueryPlanner.escapeSqlLike(queryWithoutExt)
                val directCursor = db.query(
                    "SELECT id, name, path FROM file_metadata WHERE lower(name) = ? OR lower(name) LIKE ? ESCAPE '\\' OR lower(name) LIKE ? ESCAPE '\\' LIMIT 10",
                    arrayOf(escRaw, "$escBase.%", "%$escBase%")
                )
                directCursor.use {
                    val idCol = it.getColumnIndex("id")
                    val nameCol = it.getColumnIndex("name")
                    while (it.moveToNext()) {
                        val fid = it.getLong(idCol)
                        val fname = it.getString(nameCol) ?: ""
                        val fLower = fname.lowercase()
                        val score = if (fLower == trimmedRaw || fLower.substringBeforeLast(".") == queryWithoutExt) {
                            1200.0f
                        } else if (fLower.startsWith(queryWithoutExt)) {
                            800.0f
                        } else {
                            450.0f
                        }
                        resultsMap[fid] = FtsMatch(
                            fileId = fid,
                            filename = fname,
                            snippet = "Exact match: $fname",
                            bm25Score = score,
                            pageNumber = 1
                        )
                    }
                }
            }
        } catch (_: Exception) {}

        // Stage 1: Direct file_metadata filename search
        try {
            if (isAadharQuery) {
                val aadharSql = "SELECT id, name, path FROM file_metadata WHERE (name LIKE '%aadhar%' OR name LIKE '%aadhaar%') LIMIT 10"
                val aadharCursor = db.query(aadharSql, emptyArray())
                aadharCursor.use {
                    val idCol = it.getColumnIndex("id")
                    val nameCol = it.getColumnIndex("name")
                    while (it.moveToNext()) {
                        val fid = it.getLong(idCol)
                        val fname = it.getString(nameCol) ?: ""
                        if (fid !in resultsMap) {
                            resultsMap[fid] = FtsMatch(
                                fileId = fid,
                                filename = fname,
                                snippet = "Identity Document: $fname",
                                bm25Score = 350.0f,
                                pageNumber = 1
                            )
                        }
                    }
                }
            }

            // General filename LIKE matching (escaped LIKE wildcards + boundary-checked initialisms)
            val likeClauses = mutableListOf<String>()
            val likeParams = mutableListOf<String>()
            val topicTokensForLike = if (initialism != null) plan.topicTokens else searchTokens
            for (t in topicTokensForLike) {
                val lower = SearchQueryPlanner.escapeSqlLike(t.lowercase())
                if (lower == "aadhar" || lower == "aadhaar") {
                    likeClauses.add("(name LIKE '%aadhar%' OR name LIKE '%aadhaar%')")
                } else {
                    likeClauses.add("name LIKE ? ESCAPE '\\'")
                    likeParams.add("%$lower%")
                }
            }
            if (likeClauses.isNotEmpty()) {
                val combinedWhere = if (initialism != null) {
                    val escInit = SearchQueryPlanner.escapeSqlLike(initialism)
                    likeParams.add("$escInit%")
                    likeParams.add("%\\_$escInit%")
                    likeParams.add("%-$escInit%")
                    likeParams.add("% $escInit%")
                    "((${likeClauses.joinToString(" AND ")}) OR lower(name) LIKE ? ESCAPE '\\' OR lower(name) LIKE ? ESCAPE '\\' OR lower(name) LIKE ? ESCAPE '\\' OR lower(name) LIKE ? ESCAPE '\\')"
                } else {
                    likeClauses.joinToString(" AND ")
                }
                val metaSql = "SELECT id, name, path FROM file_metadata WHERE $combinedWhere LIMIT 30"
                val metaCursor = db.query(metaSql, likeParams.toTypedArray())
                metaCursor.use {
                    val idCol = it.getColumnIndex("id")
                    val nameCol = it.getColumnIndex("name")
                    while (it.moveToNext()) {
                        val fid = it.getLong(idCol)
                        val fname = it.getString(nameCol) ?: ""
                        val nameLower = fname.lowercase()
                        val allMatch = topicTokensForLike.all { tok -> nameLower.contains(tok.lowercase()) }
                        if (!allMatch && (initialism == null || !SearchQueryPlanner.matchesInitialismBoundary(fname, initialism))) {
                            continue
                        }
                        var score = if (allMatch) 500.0f else 260.0f
                        if (isNotesQuery && (nameLower.contains("mod") || nameLower.contains("module") || nameLower.contains("unit") || nameLower.contains("lecture") || nameLower.contains("note"))) {
                            score += 80.0f
                        }
                        if (fname.startsWith("1-s2.0") || nameLower.contains("journal") || nameLower.contains("arxiv") || nameLower.contains("ieee")) {
                            score = 20.0f
                        }
                        if (isIdentityQuery && (nameLower.contains("aadhar") || nameLower.contains("aadhaar") || nameLower.contains("pan"))) {
                            score += 150.0f
                        }
                        val existing = resultsMap[fid]
                        if (existing == null || score > existing.bm25Score) {
                            val snippet = if (existing?.snippet?.startsWith("Exact match:") == true) existing.snippet else "Filename match: $fname"
                            resultsMap[fid] = FtsMatch(
                                fileId = fid,
                                filename = fname,
                                snippet = snippet,
                                bm25Score = score,
                                pageNumber = 1
                            )
                        }
                    }
                }
            }
        } catch (_: Exception) {}

        // Stage 2: Precision FTS4 search (bounded max-chunk aggregation per file_id)
        val totalDocs = getTotalDocCount()
        val ftsBestPerFile = mutableMapOf<Long, FtsMatch>()
        val ftsHitCounts = mutableMapOf<Long, Int>()

        val sqlAnd = """
            SELECT fts.file_id, fts.filename, snippet(file_fts, '<b>', '</b>', '...', -1, 32) AS snippet,
                   matchinfo(file_fts, 'pcx') AS match_data, fts.page_number
            FROM file_fts fts
            INNER JOIN file_metadata meta ON meta.id = CAST(fts.file_id AS INTEGER)
            WHERE file_fts MATCH ?
            LIMIT 250
        """.trimIndent()

        try {
            val cursor: Cursor = db.query(sqlAnd, arrayOf(plan.ftsAndQuery))
            cursor.use {
                val idCol = it.getColumnIndex("file_id")
                val nameCol = it.getColumnIndex("filename")
                val snippetCol = it.getColumnIndex("snippet")
                val dataCol = it.getColumnIndex("match_data")
                val pageCol = it.getColumnIndex("page_number")

                while (it.moveToNext()) {
                    val fId = it.getString(idCol)?.toLongOrNull() ?: continue
                    val matchBytes = if (!it.isNull(dataCol)) it.getBlob(dataCol) else null
                    val rawScore = calculateScore(matchBytes, totalDocs)
                    if (rawScore <= 0.0f) continue // Skip file_id / page_number-only matches

                    val fname = it.getString(nameCol) ?: ""
                    val snip = it.getString(snippetCol) ?: ""
                    val page = if (it.isNull(pageCol)) null else it.getString(pageCol)?.toIntOrNull()

                    ftsHitCounts[fId] = (ftsHitCounts[fId] ?: 0) + 1
                    val prev = ftsBestPerFile[fId]
                    if (prev == null || rawScore > prev.bm25Score) {
                        ftsBestPerFile[fId] = FtsMatch(fId, fname, snip, rawScore, page)
                    }
                }
            }
        } catch (_: Exception) {}

        for ((fId, best) in ftsBestPerFile) {
            val countBonus = minOf(ftsHitCounts[fId] ?: 1, 5) * 4.0f
            val score = applyDomainHeuristics(
                baseScore = best.bm25Score + countBonus,
                fname = best.filename,
                initialism = initialism,
                isNotesQuery = isNotesQuery,
                isIdentityQuery = isIdentityQuery,
                strongNotes = true
            )
            val existing = resultsMap[fId]
            if (existing != null) {
                val mergedSnippet = if (existing.snippet.startsWith("Exact match:")) existing.snippet else best.snippet
                resultsMap[fId] = existing.copy(
                    bm25Score = maxOf(existing.bm25Score, score) + 20.0f,
                    snippet = mergedSnippet,
                    pageNumber = existing.pageNumber ?: best.pageNumber
                )
            } else {
                resultsMap[fId] = best.copy(bm25Score = score + 10.0f)
            }
        }

        // Stage 3: Relaxed OR FTS query when high-precision candidates < 10
        val orQuery = plan.ftsOrQuery
        if (resultsMap.size < 10 && orQuery != null) {
            val orBestPerFile = mutableMapOf<Long, FtsMatch>()
            val sqlOr = """
                SELECT fts.file_id, fts.filename, snippet(file_fts, '<b>', '</b>', '...', -1, 32) AS snippet,
                       matchinfo(file_fts, 'pcx') AS match_data, fts.page_number
                FROM file_fts fts
                INNER JOIN file_metadata meta ON meta.id = CAST(fts.file_id AS INTEGER)
                WHERE file_fts MATCH ?
                LIMIT 200
            """.trimIndent()

            try {
                val cursor: Cursor = db.query(sqlOr, arrayOf(orQuery))
                cursor.use {
                    val idCol = it.getColumnIndex("file_id")
                    val nameCol = it.getColumnIndex("filename")
                    val snippetCol = it.getColumnIndex("snippet")
                    val dataCol = it.getColumnIndex("match_data")
                    val pageCol = it.getColumnIndex("page_number")

                    while (it.moveToNext()) {
                        val fId = it.getString(idCol)?.toLongOrNull() ?: continue
                        if (fId in resultsMap) continue
                        val matchBytes = if (!it.isNull(dataCol)) it.getBlob(dataCol) else null
                        val rawScore = calculateScore(matchBytes, totalDocs)
                        if (rawScore <= 0.0f) continue

                        val fname = it.getString(nameCol) ?: ""
                        val snip = it.getString(snippetCol) ?: ""
                        val page = if (it.isNull(pageCol)) null else it.getString(pageCol)?.toIntOrNull()
                        val prev = orBestPerFile[fId]
                        if (prev == null || rawScore > prev.bm25Score) {
                            orBestPerFile[fId] = FtsMatch(fId, fname, snip, rawScore, page)
                        }
                    }
                }
            } catch (_: Exception) {}

            for ((fId, best) in orBestPerFile) {
                val score = applyDomainHeuristics(
                    baseScore = best.bm25Score,
                    fname = best.filename,
                    initialism = initialism,
                    isNotesQuery = isNotesQuery,
                    isIdentityQuery = isIdentityQuery,
                    strongNotes = false
                )
                resultsMap[fId] = best.copy(bm25Score = score)
            }
        }

        return@withContext resultsMap.values.sortedByDescending { it.bm25Score }.take(limit)
    }

    private fun applyDomainHeuristics(
        baseScore: Float,
        fname: String,
        initialism: String?,
        isNotesQuery: Boolean,
        isIdentityQuery: Boolean,
        strongNotes: Boolean
    ): Float {
        var score = baseScore
        val nameLower = fname.lowercase()
        if (isNotesQuery) {
            if (nameLower.contains("mod") || nameLower.contains("module") || nameLower.contains("unit") || nameLower.contains("lecture") || nameLower.contains("note")) {
                score += if (strongNotes) 120.0f else 100.0f
            }
            if (initialism != null && SearchQueryPlanner.matchesInitialismBoundary(fname, initialism)) {
                score += if (strongNotes) 50.0f else 40.0f
            }
            if (fname.startsWith("1-s2.0") || nameLower.contains("arxiv") || nameLower.contains("journal") || nameLower.contains("proceedings") || nameLower.contains("ieee")) {
                score -= if (strongNotes) 100.0f else 80.0f
            }
        }

        if (isIdentityQuery) {
            if (nameLower.contains("aadhar") || nameLower.contains("aadhaar") || nameLower.contains("pan") || nameLower.contains("passport")) {
                score += if (strongNotes) 200.0f else 150.0f
            }
            if (nameLower.contains("report") || nameLower.contains("project") || nameLower.contains("ticket") || nameLower.contains("irctc") || nameLower.contains("seminar")) {
                score -= if (strongNotes) 60.0f else 50.0f
            }
        }
        return score.coerceAtLeast(0.1f)
    }

    private fun calculateScore(blob: ByteArray?, totalDocs: Long): Float {
        if (blob == null || blob.size < 8) return 0.0f
        return try {
            val buffer = ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN)
            val p = buffer.int
            val c = buffer.int

            // Weight per column: file_id = 0.0, filename = 5.0, content = 1.0, page_number = 0.0
            val weights = floatArrayOf(0.0f, 5.0f, 1.0f, 0.0f)
            val k1 = 1.2f
            val nDocs = totalDocs.toFloat().coerceAtLeast(1.0f)
            var totalScore = 0.0f

            for (phrase in 0 until p) {
                for (col in 0 until c) {
                    val hitsThisRow = buffer.int
                    @Suppress("UNUSED_VARIABLE") val hitsAllRows = buffer.int
                    val docsWithHits = buffer.int

                    val weight = if (col < weights.size) weights[col] else 1.0f
                    if (hitsThisRow > 0 && weight > 0f) {
                        val tf = (hitsThisRow * (k1 + 1.0f)) / (hitsThisRow + k1)
                        val n = docsWithHits.toFloat().coerceAtLeast(1.0f)
                        val idf = kotlin.math.ln(1.0f + ((nDocs - n + 0.5f) / (n + 0.5f))).coerceAtLeast(0.1f)
                        totalScore += tf * idf * weight
                    }
                }
            }
            totalScore
        } catch (_: Exception) {
            0.0f
        }
    }
}
