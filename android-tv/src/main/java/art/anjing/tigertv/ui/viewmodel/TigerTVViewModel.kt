package art.anjing.tigertv.ui.viewmodel

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import art.anjing.tigertv.TigerTVApplication
import art.anjing.tigertv.core.CoreService
import art.anjing.tigertv.core.PlaybackHistory
import art.anjing.tigertv.core.SHELF_SITE
import art.anjing.tigertv.core.ShelfLibrary
import art.anjing.tigertv.data.PersistenceQueue
import art.anjing.tigertv.data.normalizeCoverUrl
import art.anjing.tigertv.domain.RecentPlayback
import art.anjing.tigertv.domain.SearchResponse
import art.anjing.tigertv.domain.SearchResult
import art.anjing.tigertv.domain.VideoWork
import art.anjing.tigertv.ui.settings.LibraryPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

class TigerTVViewModel(
    private val core: CoreService,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {

    private enum class LibraryState { Idle, Loading, Ready, Failed }

    private var libraryState by mutableStateOf(LibraryState.Idle)
    val libraryFailed get() = libraryState == LibraryState.Failed
    val isRefreshingLibrary get() = libraryState == LibraryState.Loading
    var libraryConfig by mutableStateOf(core.library.config)
        private set
    private var libraryJob: Job? = null

    fun configureLibrary(value: ShelfLibrary.Config?, force: Boolean = true) {
        libraryJob?.cancel()
        core.library.configure(value)
        libraryConfig = value
        libraryState = LibraryState.Idle
        if (value == null) {
            publishResults(searchState)
            return
        }
        libraryState = LibraryState.Loading
        libraryJob = viewModelScope.launch {
            val result = runSafely { withContext(ioDispatcher) { core.library.refresh(force) } }
            ensureActive()
            libraryState = if (result.isSuccess) LibraryState.Ready else LibraryState.Failed
            publishResults(searchState)
        }
    }

    fun browseLibrary() {
        clearResults()
        publishResults(SearchState.Library(""))
        if (!isRefreshingLibrary) libraryConfig?.let { configureLibrary(it, force = false) }
    }

    fun danmakuClient(baseUrl: String) = core.danmakuClient(baseUrl)

    private val persistence = PersistenceQueue(ioDispatcher)

    var keyword by mutableStateOf("")
        private set

    private sealed interface SearchState {
        val query: String

        data class Loading(override val query: String, val response: SearchResponse? = null) : SearchState
        data class Complete(val response: SearchResponse) : SearchState {
            override val query get() = response.keyword
        }
        data class Library(override val query: String) : SearchState
        data class Failed(override val query: String) : SearchState
    }

    private var searchState by mutableStateOf<SearchState?>(null)
    fun filterLibrary(query: String) {
        if (isLibraryBrowse) publishResults(SearchState.Library(query))
    }

    val isLibraryBrowse get() = searchState is SearchState.Library
    val hasResultsSession get() = searchState != null
    val submittedKeyword get() = searchState?.query.orEmpty()
    val isSearching get() = searchState is SearchState.Loading
    private data class Results(val works: List<VideoWork>, val keys: Map<String, String> = emptyMap())
    private var results by mutableStateOf(Results(emptyList()))
    val works get() = results.works
    fun cardKey(work: VideoWork) = results.keys[work.id] ?: work.id

    private fun publishResults(state: SearchState?) {
        searchState = state
        val online = when (state) {
            is SearchState.Loading -> state.response
            is SearchState.Complete -> state.response
            else -> null
        } ?: SearchResponse(state?.query.orEmpty().trim(), emptyList())
        if (state == null || libraryConfig == null || state is SearchState.Library) {
            results = Results(if (state is SearchState.Library) core.library.merge(online).works else online.works)
            return
        }
        val merged = core.library.merge(online).works
        val previous = works
        if (results.keys.isEmpty() && merged.size >= previous.size &&
            previous.indices.all { previous[it].id == merged[it].id }
        ) {
            results = Results(merged)
            return
        }
        val order = HashMap<String, Int>(previous.size)
        previous.forEachIndexed { i, work -> order[cardKey(work)] = i }
        val keys = mutableMapOf<String, String>()
        for (work in merged) {
            val local = work.sources.firstOrNull { it.siteKey == SHELF_SITE }?.resourceId?.key
            if (local != null && local in order && work.id !in order) keys[work.id] = local
        }
        results = Results(merged.sortedBy { order[keys[it.id] ?: it.id] ?: Int.MAX_VALUE }, keys)
    }

    val searchErrorMessage get() = when {
        works.isNotEmpty() -> null
        searchState is SearchState.Failed -> "资源暂不可用"
        isLibraryBrowse && libraryFailed -> "无法连接 TigerShelf"
        else -> null
    }

    internal var viewingHistory by mutableStateOf<PlaybackHistory?>(null)
        private set
    val recentPlayback by derivedStateOf { viewingHistory?.recent().orEmpty() }
    val recentPlaybackLoaded get() = viewingHistory != null

    private val workCovers = mutableStateMapOf<String, String>()

    fun cardSource(work: VideoWork): SearchResult = viewingHistory?.cardSource(work.id) ?: work.displaySource

    fun workCover(id: String): String? = workCovers[id] ?: viewingHistory?.cardPoster(id)

    fun rememberWorkCover(id: String, url: String) {
        if (workCovers[id] == url) return
        if (id !in workCovers && workCovers.size >= MAX_WORK_COVERS) {
            workCovers.keys.firstOrNull()?.let(workCovers::remove)
        }
        workCovers[id] = url
    }

    fun removeRecent(item: RecentPlayback) {
        persistence.enqueue { core.history.removeRecent(item) }
    }

    fun rememberRecentCover(id: String, url: String) {
        rememberWorkCover(id, url)
        if (viewingHistory?.cardPoster(id) != url) {
            persistence.enqueue { core.history.rememberRecentPoster(id, url) }
        }
    }

    private val detailRequests = DetailRequests(viewModelScope) { source, refresh ->
        runSafely { withContext(ioDispatcher) { if (source.siteKey == SHELF_SITE) core.library.fetch(source.vodId) else core.catalog.fetch(source, refresh) } }
    }

    internal val detail = DetailSession(
        viewModelScope, detailRequests, core.history, persistence,
        onlineSources = { local ->
            runSafely {
                withContext(ioDispatcher) {
                    val results = core.library.merge(core.catalog.search(local.vodName))
                    results.works.singleOrNull { work ->
                        work.sources.any { it.resourceId == local.resourceId }
                    }?.sources.orEmpty().filter { it.siteKey != SHELF_SITE }
                }
            }.getOrDefault(emptyList())
        },
        works = { works }, historySnapshot = { viewingHistory },
        cancelCoverLoads = ::cancelCoverLoads, workCover = ::workCover,
    )

    var configErrorMessage by mutableStateOf<String?>(null)
        private set

    val searchHistory = core.history.searches
    internal val recommendations = Recommendations(core.hotSearch, viewModelScope, ioDispatcher)

    private val _coverFallbacks = mutableStateMapOf<String, String>()
    val coverFallbacks: Map<String, String> get() = _coverFallbacks

    private val coverJobs = mutableMapOf<String, Job>()
    private val coverFallbackPermits = Semaphore(3)
    private val attemptedCoverKeys = mutableSetOf<String>()
    private var searchGeneration = 0

    private var searchJob: Job? = null
    private var configJob: Job? = null

    init {
        loadConfig()
        persistence.enqueue { core.history.searchHistory() }
        viewModelScope.launch { core.history.playback.collect { viewingHistory = it } }
        viewModelScope.launch { withContext(ioDispatcher) { core.history.snapshot() } }
    }

    private fun loadConfig() {
        configJob?.cancel()
        configJob = viewModelScope.launch {
            val result = runSafely { withContext(ioDispatcher) { core.config.load() } }
            ensureActive()
            configErrorMessage = if (result.isSuccess) null else "资源暂不可用"
        }
    }

    fun retryLoadConfig() {
        loadConfig()
    }

    fun loadCoverFallbackIfPossible(work: VideoWork) {
        if (work.id in coverJobs) return
        val generation = searchGeneration
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                var sources = work.orderedSources
                do {
                    sources = works.firstOrNull { it.id == work.id }?.orderedSources ?: sources
                    for (source in sources) {
                        if (generation != searchGeneration) return@launch
                        if (source.siteKey == SHELF_SITE) continue
                        val key = source.resourceId.key
                        normalizeCoverUrl(source.vodPic)?.let { return@launch }
                        _coverFallbacks[key]?.let { return@launch }
                        if (!attemptedCoverKeys.add(key)) continue
                        val url = coverFallbackPermits.withPermit {
                            detailRequests.detailForCover(source)?.vodPic?.let(::normalizeCoverUrl)
                                ?: runSafely { withContext(ioDispatcher) { core.covers.resolve(source) } }.getOrNull()?.let(::normalizeCoverUrl)
                        }
                        ensureActive()
                        if (url != null) {
                            _coverFallbacks[key] = url
                            return@launch
                        }
                    }
                } while (works.firstOrNull { it.id == work.id }?.orderedSources.orEmpty().any { it !in sources })
            } finally {
                if (coverJobs[work.id] === coroutineContext[Job]) coverJobs.remove(work.id)
            }
        }
        coverJobs[work.id] = job
        job.start()
    }

    fun onKeywordChange(value: String) {
        keyword = value
    }

    fun search(): Boolean = search(keyword)

    fun retrySearch() {
        if (isLibraryBrowse) configureLibrary(libraryConfig)
        else search(submittedKeyword, refresh = true)
    }

    private fun search(query: String, refresh: Boolean = false): Boolean {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return false
        val previous = (searchState as? SearchState.Complete)?.response?.takeIf { it.keyword == trimmed }
        clearResults()
        if (!isRefreshingLibrary) libraryConfig?.let { configureLibrary(it, force = false) }
        publishResults(SearchState.Loading(trimmed, previous))
        addHistory(trimmed)

        searchJob = viewModelScope.launch {
            val requestContext = coroutineContext
            val result = runSafely {
                withContext(ioDispatcher) {
                    core.catalog.search(trimmed, refresh = refresh || previous != null, previous = previous) { update ->
                        withContext(Dispatchers.Main) {
                            if (requestContext[Job]?.isActive != false) {
                                publishResults(SearchState.Loading(trimmed, update))
                            }
                        }
                    }
                }
            }
            ensureActive()
            val response = result.getOrNull()
            if (response != null) {
                configErrorMessage = null
                publishResults(SearchState.Complete(response))
            } else {
                publishResults(previous?.let { SearchState.Complete(it) } ?: SearchState.Failed(trimmed))
            }
        }
        return true
    }

    private fun cancelCoverLoads(keep: String? = null) {
        searchGeneration++
        for (id in coverJobs.keys.toList()) {
            if (id != keep) coverJobs.remove(id)?.cancel()
        }
        attemptedCoverKeys.clear()
    }

    fun clearResults(keepCompleted: Boolean = false) {
        searchJob?.cancel()
        cancelCoverLoads()
        _coverFallbacks.clear()
        detail.leaveDetail(clearAll = true)
        if (!keepCompleted || searchState !is SearchState.Complete) publishResults(null)
    }

    private fun addHistory(item: String) {
        persistence.enqueue { core.history.addSearchHistory(item) }
    }

    fun removeHistory(item: String) {
        persistence.enqueue { core.history.removeSearchHistory(item) }
    }

    fun clearHistory() {
        persistence.enqueue { core.history.clearSearchHistory() }
    }

    internal suspend fun awaitPersistence() = persistence.awaitPending()

    companion object {
        private const val MAX_WORK_COVERS = 200
    }
}

@Suppress("UNCHECKED_CAST")
class TigerTVViewModelFactory(
    private val application: TigerTVApplication
) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(TigerTVViewModel::class.java)) {
            val vm = TigerTVViewModel(application.core)
            LibraryPreferences.load(application)?.let { saved ->
                vm.configureLibrary(application.core.library.config ?: saved, false)
            }
            return vm as T
        }
        throw IllegalArgumentException("Unknown ViewModel class")
    }
}

internal suspend inline fun <T> runSafely(block: suspend () -> T): Result<T> = try {
    Result.success(block())
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Result.failure(e)
}
