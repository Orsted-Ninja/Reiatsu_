package com.storagesense.app.ui.search

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.storagesense.app.action.ActionEngine
import com.storagesense.app.ai.llm.IntentParser
import com.storagesense.app.domain.model.ActionProposal
import com.storagesense.app.domain.model.FileCategory
import com.storagesense.app.domain.model.FileItem
import com.storagesense.app.domain.model.SearchResult
import com.storagesense.app.domain.model.SearchSource
import com.storagesense.app.domain.model.StorageIntent
import com.storagesense.app.domain.repository.FileRepository
import com.storagesense.app.domain.repository.SearchRepository
import com.storagesense.app.domain.usecase.DuplicateDetectionUseCase
import com.storagesense.app.domain.usecase.HybridSearchUseCase
import com.storagesense.app.indexing.IndexingPipeline
import com.storagesense.app.indexing.StorageIndexManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

enum class SearchFilter {
    ALL,
    PINNED,
    PHOTOS,
    VIDEOS,
    DOCUMENTS,
    AUDIO,
    LARGE_FILES,
    DUPLICATES,
    RECENT,
    OLDER_THAN_YEAR
}

enum class SearchSort {
    RELEVANCE,
    SIZE,
    DATE,
    NAME
}

data class SearchUiState(
    val query: String = "",
    val activeFilter: SearchFilter = SearchFilter.ALL,
    val activeSort: SearchSort = SearchSort.RELEVANCE,
    val results: List<SearchResult> = emptyList(),
    val isSearching: Boolean = false,
    val totalIndexedCount: Int = 0,
    val suggestedSearches: List<String> = listOf(
        "Find videos larger than 500 MB",
        "Show screenshots from last month",
        "Find duplicate photos",
        "Find PDFs containing invoice",
        "Files I haven't opened in 6 months"
    ),
    val selectedPaths: Set<String> = emptySet(),
    val pendingActionProposal: ActionProposal? = null,
    val detailText: String? = null,
    val isExtractingText: Boolean = false,
    val actionResultMessage: String? = null
)

@HiltViewModel
class SearchViewModel @Inject constructor(
    private val hybridSearchUseCase: HybridSearchUseCase,
    private val fileRepository: FileRepository,
    private val searchRepository: SearchRepository,
    private val indexingPipeline: IndexingPipeline,
    private val duplicateDetectionUseCase: DuplicateDetectionUseCase,
    private val intentParser: IntentParser,
    private val actionEngine: ActionEngine,
    private val storageIndexManager: StorageIndexManager
) : ViewModel() {

    private val _uiState = MutableStateFlow(SearchUiState())
    val uiState: StateFlow<SearchUiState> = _uiState.asStateFlow()

    private var searchJob: Job? = null

    init {
        viewModelScope.launch {
            val count = withContext(Dispatchers.IO) { fileRepository.getTotalIndexedCount() }
            _uiState.update { it.copy(totalIndexedCount = count) }
            launchSearch("", _uiState.value.activeFilter, _uiState.value.activeSort)
        }

        viewModelScope.launch {
            storageIndexManager.progress.collect { prog ->
                if (!prog.isRunning) {
                    val count = withContext(Dispatchers.IO) { fileRepository.getTotalIndexedCount() }
                    _uiState.update { it.copy(totalIndexedCount = count) }
                    if (_uiState.value.query.isBlank() && count > 0 && _uiState.value.results.isEmpty()) {
                        launchSearch("", _uiState.value.activeFilter, _uiState.value.activeSort)
                    }
                }
            }
        }

        viewModelScope.launch {
            actionEngine.actionEvents.collect {
                val count = withContext(Dispatchers.IO) { fileRepository.getTotalIndexedCount() }
                _uiState.update { it.copy(totalIndexedCount = count) }
                launchSearch(_uiState.value.query, _uiState.value.activeFilter, _uiState.value.activeSort)
            }
        }
    }

    fun onQueryChange(newQuery: String) {
        _uiState.update { it.copy(query = newQuery) }
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            delay(250)
            executeSearch(newQuery, _uiState.value.activeFilter, _uiState.value.activeSort)
        }
    }

    fun onFilterSelect(filter: SearchFilter) {
        val newFilter = if (_uiState.value.activeFilter == filter) SearchFilter.ALL else filter
        _uiState.update { it.copy(activeFilter = newFilter) }
        launchSearch(_uiState.value.query, newFilter, _uiState.value.activeSort)
    }

    fun onSortSelect(sort: SearchSort) {
        _uiState.update {
            it.copy(
                activeSort = sort,
                results = applySorting(it.results, sort)
            )
        }
    }

    fun onSuggestionClick(suggestion: String) {
        _uiState.update { it.copy(query = suggestion) }
        launchSearch(suggestion, _uiState.value.activeFilter, _uiState.value.activeSort)
    }

    fun deleteFile(file: FileItem) {
        viewModelScope.launch {
            val proposal = actionEngine.proposeTrash(listOf(file), "Move ${file.name} to Trash")
            val result = withContext(Dispatchers.IO) { actionEngine.executeAction(proposal) }
            val newTotal = withContext(Dispatchers.IO) { fileRepository.getTotalIndexedCount() }
            _uiState.update { state ->
                state.copy(
                    actionResultMessage = "${result.message} (staged in trash)",
                    totalIndexedCount = newTotal,
                    selectedPaths = state.selectedPaths - file.path,
                    results = state.results.filter { it.file.path != file.path }
                )
            }
        }
    }

    fun toggleSelection(path: String) {
        _uiState.update { state ->
            val updated = if (path in state.selectedPaths) state.selectedPaths - path else state.selectedPaths + path
            state.copy(selectedPaths = updated)
        }
    }

    fun selectAllResults() {
        _uiState.update { state ->
            state.copy(selectedPaths = state.results.map { it.file.path }.toSet())
        }
    }

    fun clearSelection() {
        _uiState.update { it.copy(selectedPaths = emptySet()) }
    }

    fun requestTrashSelected() {
        val state = _uiState.value
        val targets = state.results.map { it.file }.filter { it.path in state.selectedPaths }
        if (targets.isEmpty()) return
        val proposal = actionEngine.proposeTrash(targets, "Move ${targets.size} selected file(s) to Trash")
        _uiState.update { it.copy(pendingActionProposal = proposal) }
    }

    fun dismissPendingAction() {
        _uiState.update { it.copy(pendingActionProposal = null) }
    }

    fun confirmPendingAction(proposal: ActionProposal) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { actionEngine.executeAction(proposal) }
            val trashedPaths = proposal.targetFiles.map { it.path }.toSet()
            val newTotal = withContext(Dispatchers.IO) { fileRepository.getTotalIndexedCount() }
            _uiState.update { state ->
                state.copy(
                    pendingActionProposal = null,
                    selectedPaths = state.selectedPaths - trashedPaths,
                    totalIndexedCount = newTotal,
                    actionResultMessage = "${result.message} (staged in trash)",
                    results = state.results.filterNot { it.file.path in trashedPaths }
                )
            }
        }
    }

    fun togglePin(file: FileItem) {
        viewModelScope.launch {
            val newPinned = !file.isImportant
            withContext(Dispatchers.IO) {
                val id = if (file.id != 0L) file.id else fileRepository.insertOrUpdate(file.copy(isImportant = newPinned))
                if (id != 0L) {
                    fileRepository.setImportant(id, newPinned)
                }
            }
            _uiState.update { state ->
                val updatedResults = state.results.map { res ->
                    if (res.file.path == file.path) res.copy(file = res.file.copy(isImportant = newPinned)) else res
                }
                val finalResults = if (state.activeFilter == SearchFilter.PINNED && !newPinned) {
                    updatedResults.filterNot { it.file.path == file.path }
                } else {
                    updatedResults
                }
                state.copy(
                    results = finalResults,
                    actionResultMessage = if (newPinned) "Pinned ${file.name} (protected from cleanup)" else "Unpinned ${file.name}"
                )
            }
        }
    }

    fun prepareDetailForFile(file: FileItem) {
        _uiState.update { it.copy(detailText = null, isExtractingText = false) }
        if (file.id <= 0L) return
        viewModelScope.launch {
            val cached = withContext(Dispatchers.IO) { searchRepository.getStoredTextForFile(file.id) }
            if (!cached.isNullOrBlank() && cached != file.name) {
                _uiState.update { it.copy(detailText = cached) }
            }
        }
    }

    fun extractDetailText(file: FileItem) {
        if (_uiState.value.isExtractingText) return
        _uiState.update { it.copy(isExtractingText = true) }
        viewModelScope.launch {
            val extracted = try {
                indexingPipeline.getOrExtractReadableText(file)
            } catch (_: Exception) {
                ""
            }
            _uiState.update {
                it.copy(
                    isExtractingText = false,
                    detailText = extracted.ifBlank { null },
                    actionResultMessage = if (extracted.isBlank()) "No readable text found in ${file.name}" else null
                )
            }
        }
    }

    fun dismissActionToast() {
        _uiState.update { it.copy(actionResultMessage = null) }
    }

    private fun launchSearch(query: String, filter: SearchFilter, sort: SearchSort) {
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            executeSearch(query, filter, sort)
        }
    }

    private suspend fun executeSearch(query: String, filter: SearchFilter, sort: SearchSort) {
        _uiState.update { it.copy(isSearching = true) }
        try {
            val sorted = withContext(Dispatchers.Default) {
                val rawResults = when {
                    filter == SearchFilter.DUPLICATES || query.contains("duplicate", ignoreCase = true) -> {
                        val dups = duplicateDetectionUseCase.findExactDuplicates()
                        dups.flatMap { group ->
                            group.deleteCandidates.map { file ->
                                SearchResult(
                                    file = file,
                                    matchedSnippet = "Duplicate copy (${file.formattedSize}) · Original kept in ${group.keepCandidate.path}",
                                    score = 1.0f,
                                    source = SearchSource.METADATA
                                )
                            }
                        }
                    }

                    filter == SearchFilter.LARGE_FILES || query.contains("500 mb", ignoreCase = true) -> {
                        val large = withContext(Dispatchers.IO) { fileRepository.getFilesLargerThan(500L * 1024L * 1024L) }
                        large.map {
                            SearchResult(
                                file = it,
                                matchedSnippet = "Large file (${it.formattedSize}) at ${it.path}",
                                score = 0.95f,
                                source = SearchSource.METADATA
                            )
                        }
                    }

                    query.isBlank() -> {
                        val all = withContext(Dispatchers.IO) { fileRepository.getAllFiles() }
                        val preFiltered = applyCategoryFilter(all, filter)
                        preFiltered.sortedByDescending { it.lastModifiedEpochMs }.take(80).map {
                            SearchResult(
                                file = it,
                                matchedSnippet = "File in ${it.path}",
                                score = 0.5f,
                                source = SearchSource.METADATA
                            )
                        }
                    }

                    else -> {
                        val parsed = intentParser.parse(query, useLlm = false)
                        if (parsed is StorageIntent.Search) {
                            hybridSearchUseCase(query = parsed.query, isImageSearch = parsed.isImageSearch)
                        } else if (parsed is StorageIntent.Filter) {
                            val items = withContext(Dispatchers.IO) {
                                when {
                                    parsed.folderKeyword != null -> fileRepository.getFilesByFolderKeyword(parsed.folderKeyword, parsed.category?.name)
                                    parsed.category != null -> fileRepository.getFilesByCategory(parsed.category.name)
                                    parsed.minSizeBytes != null && parsed.minSizeBytes > 0 -> fileRepository.getFilesLargerThan(parsed.minSizeBytes)
                                    else -> fileRepository.getAllFiles()
                                }
                            }
                            items.map {
                                SearchResult(
                                    file = it,
                                    matchedSnippet = "Matched query: ${parsed.label}",
                                    score = 0.9f,
                                    source = SearchSource.METADATA
                                )
                            }
                        } else {
                            hybridSearchUseCase(query = query)
                        }
                    }
                }

                val filtered = if (query.isBlank() || filter == SearchFilter.ALL || filter == SearchFilter.DUPLICATES || filter == SearchFilter.LARGE_FILES) {
                    rawResults
                } else {
                    val allowed = applyCategoryFilter(rawResults.map { it.file }, filter).map { it.path }.toSet()
                    rawResults.filter { it.file.path in allowed }
                }

                applySorting(filtered, sort)
            }

            _uiState.update { it.copy(results = sorted) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            _uiState.update { it.copy(results = emptyList()) }
        } finally {
            _uiState.update { it.copy(isSearching = false) }
        }
    }

    private fun applyCategoryFilter(items: List<FileItem>, filter: SearchFilter): List<FileItem> {
        if (filter == SearchFilter.ALL || filter == SearchFilter.DUPLICATES || filter == SearchFilter.LARGE_FILES) return items
        val now = System.currentTimeMillis()
        return items.filter { f ->
            when (filter) {
                SearchFilter.PINNED -> f.isImportant
                SearchFilter.PHOTOS -> f.category == FileCategory.IMAGE_PHOTO || f.category == FileCategory.IMAGE_SCREENSHOT
                SearchFilter.VIDEOS -> f.category == FileCategory.VIDEO
                SearchFilter.DOCUMENTS -> f.category == FileCategory.DOCUMENT_PDF ||
                    f.category == FileCategory.DOCUMENT_WORD ||
                    f.category == FileCategory.DOCUMENT_SLIDES ||
                    f.category == FileCategory.DOCUMENT_TEXT
                SearchFilter.AUDIO -> f.category == FileCategory.AUDIO
                SearchFilter.RECENT -> (now - f.lastModifiedEpochMs) <= (7L * 24L * 60L * 60L * 1000L)
                SearchFilter.OLDER_THAN_YEAR -> (now - f.lastModifiedEpochMs) >= (365L * 24L * 60L * 60L * 1000L)
                else -> true
            }
        }
    }

    private fun applySorting(list: List<SearchResult>, sort: SearchSort): List<SearchResult> {
        return when (sort) {
            SearchSort.RELEVANCE -> list.sortedByDescending { it.score }
            SearchSort.SIZE -> list.sortedByDescending { it.file.sizeBytes }
            SearchSort.DATE -> list.sortedByDescending { it.file.lastModifiedEpochMs }
            SearchSort.NAME -> list.sortedBy { it.file.name.lowercase() }
        }
    }
}
