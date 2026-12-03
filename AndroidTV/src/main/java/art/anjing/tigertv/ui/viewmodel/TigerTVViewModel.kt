package art.anjing.tigertv.ui.viewmodel

import android.util.Log
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import art.anjing.tigertv.TigerTVApplication
import art.anjing.tigertv.core.CoreService
import art.anjing.tigertv.core.PlaybackHistory
import art.anjing.tigertv.core.productDefaults
import art.anjing.tigertv.data.PersistenceQueue
import art.anjing.tigertv.data.Result
import art.anjing.tigertv.data.normalizeCoverUrl
import art.anjing.tigertv.domain.EpisodeLink
import art.anjing.tigertv.domain.FetchResponse
import art.anjing.tigertv.domain.HotSearchCategory
import art.anjing.tigertv.domain.HotSearchItem
import art.anjing.tigertv.domain.PlaybackSource
import art.anjing.tigertv.domain.RecentPlayback
import art.anjing.tigertv.domain.SearchResponse
import art.anjing.tigertv.domain.SearchResult
import art.anjing.tigertv.domain.SourceSite
import art.anjing.tigertv.domain.VideoWork
import art.anjing.tigertv.domain.episodePositionKey
import art.anjing.tigertv.domain.workId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

class TigerTVViewModel(
    private val core: CoreService,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {

    fun danmakuClient(baseUrl: String) = core.danmakuClient(baseUrl)

    private val persistence = PersistenceQueue()

    var keyword by mutableStateOf("")
        private set

    private sealed interface SearchState {
        val query: String

        data class Loading(override val query: String, val response: SearchResponse? = null) : SearchState
        data class Complete(val response: SearchResponse) : SearchState {
            override val query get() = response.keyword
        }
        data class Failed(override val query: String) : SearchState
    }

    private var searchState by mutableStateOf<SearchState?>(null)
    val submittedKeyword get() = searchState?.query.orEmpty()
    val isSearching get() = searchState is SearchState.Loading
    val searchErrorMessage get() = if (searchState is SearchState.Failed) "搜索失败" else null
    val hasPartialSearchResults get() = (searchState as? SearchState.Complete)?.response?.failedSites?.let { it > 0 } == true
    val works get() = when (val state = searchState) {
        is SearchState.Loading -> state.response?.works.orEmpty()
        is SearchState.Complete -> state.response.works
        else -> emptyList()
    }

    private data class DetailVisit(
        val work: VideoWork,
        val recent: RecentPlayback? = null,
        val autoResume: Boolean = recent != null,
    )
    private var detailVisit by mutableStateOf<DetailVisit?>(null)
    private val selectedWork get() = detailVisit?.work?.let { opening ->
        val updated = works.firstOrNull { it.id == opening.id }
        if (updated == null) opening
        else if (detailVisit?.recent == null) updated
        else opening.copy(sources = (updated.sources + opening.sources).distinctBy { it.coverKey })
    }
    var returnWorkId by mutableStateOf<String?>(null)
        private set
    var returnEpisodeIndex by mutableStateOf<Int?>(null)
        private set

    fun clearReturnWork() {
        returnWorkId = null
    }

    fun clearReturnEpisode() {
        returnEpisodeIndex = null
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

    fun rememberRecentCover(id: String, url: String) {
        rememberWorkCover(id, url)
        if (viewingHistory?.cardPoster(id) != url) {
            persistence.enqueue { core.history.rememberRecentPoster(id, url) }
        }
    }

    fun openRecentPlayback(recent: RecentPlayback) {
        val source = recent.source
        val sources = listOf(source, recent.cardSource)
            .filter { it.coverKey == source.coverKey || workId(it) == recent.workId }
            .distinctBy { it.coverKey }
        detailVisit = DetailVisit(VideoWork(recent.workId, source.vodName, sources, source.coverKey), recent)
        returnEpisodeIndex = null
        selectResult(source, forceRefresh = true)
    }

    val exactRecentEpisode: Int?
        get() {
            if (isFetching) return null
            val recent = detailVisit?.takeIf { it.autoResume }?.recent ?: return null
            if (selectedResult?.coverKey != recent.source.coverKey) return null
            return fetchResponse?.playSources?.getOrNull(selectedPlaybackSourceIndex)?.bookmarkedIndex(recent.bookmark)
        }

    fun takeExactRecentEpisode(): Int? = exactRecentEpisode.also {
        detailVisit = detailVisit?.copy(autoResume = false)
    }

    val availableSources: List<SearchResult>
        get() = selectedWork?.sources.orEmpty()
    var configuredSites by mutableStateOf<List<SourceSite>>(emptyList())
        private set
    val hasPendingSources get() = detailVisit?.recent == null && (searchState as? SearchState.Loading)?.let { pending ->
        configuredSites.any { it.id !in pending.response?.settledSites.orEmpty() }
    } == true
    val selectedPlaybackSourceIndex get() = (resourceDetail as? ResourceDetail.Ready)?.lineIndex ?: 0
    val episodes get() = fetchResponse?.playSources?.getOrNull(selectedPlaybackSourceIndex)?.episodes
        ?: emptyList()

    fun selectPlaybackSource(index: Int) {
        val detail = resourceDetail as? ResourceDetail.Ready ?: return
        if (detail.response.playSources.getOrNull(index) == null || index == detail.lineIndex) return
        clearPlayback()
        returnEpisodeIndex = null
        resourceDetail = detail.copy(lineIndex = index)
    }

    private sealed interface ResourceDetail {
        val source: SearchResult
        data class Loading(override val source: SearchResult) : ResourceDetail
        data class Ready(override val source: SearchResult, val response: FetchResponse, val lineIndex: Int) : ResourceDetail
        data class Failed(override val source: SearchResult) : ResourceDetail
    }

    private var resourceDetail by mutableStateOf<ResourceDetail?>(null)
    val selectedResult get() = resourceDetail?.source
    val fetchResponse get() = (resourceDetail as? ResourceDetail.Ready)?.response
    val isFetching get() = resourceDetail is ResourceDetail.Loading
    val fetchErrorMessage get() = if (resourceDetail is ResourceDetail.Failed) "资源加载失败" else null

    private val detailRequests = DetailRequests(viewModelScope) { source ->
        runSafely { withContext(ioDispatcher) { core.catalog.fetch(source) } }
    }

    fun cachedDetail(source: SearchResult): FetchResponse? = detailRequests.cachedDetail(source)
    fun isDetailLoading(source: SearchResult): Boolean = detailRequests.isDetailLoading(source)

    suspend fun preloadDetails(sources: List<SearchResult>) {
        for (source in sources) {
            if (source.resourceId != selectedResult?.resourceId &&
                cachedDetail(source) == null &&
                !detailRequests.hasFailed(source)
            ) {
                detailRequests.requestDetail(source).await()
            }
        }
    }

    private fun cancelDetailRequests(clearAll: Boolean = false) {
        fetchJob?.cancel()
        if (clearAll) detailRequests.clearAll() else detailRequests.cancelPending()
    }

    var configErrorMessage by mutableStateOf<String?>(null)
        private set

    val selectedEpisodeIndex get() = playbackSession?.index ?: -1
    val playbackUrl get() = playbackSession?.episodes?.getOrNull(selectedEpisodeIndex)?.url
    val playbackErrorMessage get() = if (activePlayback?.phase == PlaybackPhase.Failed) "无法播放" else null
    val endedPlaybackAttempt get() = activePlayback?.takeIf { it.phase == PlaybackPhase.Ended }?.session?.attempt

    private enum class PlaybackPhase { Preparing, Playing, Ended, Failed }
    private class PlaybackAttempt(val session: PlaybackSession) {
        var phase by mutableStateOf(PlaybackPhase.Preparing)
        var positionMillis = session.positionMillis
        var lastDiskSaveAtMillis = -1L
    }
    private var activePlayback by mutableStateOf<PlaybackAttempt?>(null)
    private var nextPlaybackAttempt = 0

    val searchHistory = mutableStateListOf<String>()
    var hotSearches by mutableStateOf<List<HotSearchItem>>(emptyList())
        private set
    var hotSearchCategories by mutableStateOf<List<HotSearchCategory>>(emptyList())
        private set
    var selectedHotCategory by mutableStateOf("")
        private set
    var isLoadingHotSearches by mutableStateOf(false)
        private set
    var hotSearchRevision by mutableIntStateOf(0)
        private set

    val coverFallbacks = mutableStateMapOf<String, String>()

    data class PlaybackSession(
        val workId: String,
        val source: SearchResult,
        val display: SearchResult,
        val title: String,
        val year: String,
        val line: String,
        val episodes: List<EpisodeLink>,
        val index: Int,
        val positionMillis: Long,
        val attempt: Int = 0,
    ) {
        val site get() = source.site
        val sourceKey get() = source.coverKey
        val episode get() = episodes[index].name
        val url get() = episodes[index].url
    }

    val playbackSession get() = activePlayback?.session

    private fun attemptFor(session: PlaybackSession) = activePlayback?.takeIf { it.session === session }

    fun playbackDidStart(session: PlaybackSession) {
        val attempt = attemptFor(session) ?: return
        if (attempt.phase != PlaybackPhase.Preparing) return
        attempt.phase = PlaybackPhase.Playing
        persistence.enqueue {
            core.history.recordPlayback(
                workId = session.workId,
                site = session.site,
                line = session.line,
                episode = session.episode,
                source = session.source,
                index = session.index,
                cardSource = session.display,
                cardPoster = workCover(session.workId),
            )
        }
    }

    fun savePlaybackPosition(
        session: PlaybackSession,
        positionMillis: Long,
        percent: Int? = null,
        force: Boolean = false,
    ) {
        val attempt = attemptFor(session) ?: return
        if (attempt.phase != PlaybackPhase.Playing || positionMillis < 0) return
        attempt.positionMillis = positionMillis
        val now = android.os.SystemClock.elapsedRealtime()
        val shouldPersist = force || positionMillis == 0L || percent == 100 ||
            attempt.lastDiskSaveAtMillis < 0L || now == 0L || now - attempt.lastDiskSaveAtMillis >= 30_000L
        if (!shouldPersist) return
        attempt.lastDiskSaveAtMillis = now
        persistence.enqueue {
            core.history.recordPlaybackPosition(
                workId = session.workId,
                site = session.site,
                line = session.line,
                episode = session.episode,
                positionMillis = positionMillis,
                progressPercent = percent,
                sourceKey = session.sourceKey,
                index = session.index,
            )
        }
    }

    fun playbackDidEnd(session: PlaybackSession): Boolean {
        val attempt = attemptFor(session) ?: return false
        if (attempt.phase != PlaybackPhase.Playing) return false
        savePlaybackPosition(session, 0, 100)
        attempt.phase = PlaybackPhase.Ended
        return true
    }

    fun playbackDidFail(session: PlaybackSession, message: String) {
        val attempt = attemptFor(session) ?: return
        if (attempt.phase == PlaybackPhase.Ended || attempt.phase == PlaybackPhase.Failed) return
        attempt.phase = PlaybackPhase.Failed
        Log.w("TigerTV", message)
    }

    private val coverJobs = mutableMapOf<String, Deferred<String?>>()
    private val coverFallbackPermits = Semaphore(3)
    private val attemptedCoverKeys = mutableSetOf<String>()
    private var searchGeneration = 0
    private var historyRevision = 0

    private var searchJob: Job? = null
    private var fetchJob: Job? = null
    private var configJob: Job? = null
    private var hotSearchGeneration = 0
    private var hotWarmJob: Job? = null
    private val warmedHotSearches = mutableMapOf<String, List<HotSearchItem>>()

    init {
        loadConfig()
        loadSearchHistory()
        viewModelScope.launch { core.history.playback.collect { viewingHistory = it } }
        viewModelScope.launch { withContext(ioDispatcher) { core.history.snapshot() } }
    }

    private suspend inline fun <T> runSafely(block: suspend () -> T): Result<T> = try {
        Result.Success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.Error(e)
    }

    fun loadHotSearchCategories() {
        hotSearchCategories = core.hotSearch.categories()
        if (selectedHotCategory.isEmpty()) selectedHotCategory = hotSearchCategories.firstOrNull()?.id.orEmpty()
    }

    fun cancelHotSearchWarmup() {
        hotWarmJob?.cancel()
        hotWarmJob = null
    }

    fun selectHotSearchCategory(category: String) {
        if (category == selectedHotCategory || hotSearchCategories.none { it.id == category }) return
        hotWarmJob?.cancel()
        hotWarmJob = null
        hotSearchGeneration++
        hotSearches = warmedHotSearches[category].orEmpty()
        isLoadingHotSearches = hotSearches.isEmpty()
        selectedHotCategory = category
    }

    fun retryHotSearches() {
        hotSearchRevision++
    }

    suspend fun loadHotSearches() {
        val category = selectedHotCategory
        if (category.isEmpty()) return
        val generation = ++hotSearchGeneration
        isLoadingHotSearches = hotSearches.isEmpty()
        try {
            val titles = runSafely {
                withContext(ioDispatcher) {
                    core.hotSearch.load(category) { batch ->
                        withContext(Dispatchers.Main.immediate) {
                            if (generation == hotSearchGeneration && selectedHotCategory == category) {
                                hotSearches = batch
                                isLoadingHotSearches = false
                            }
                        }
                    }
                }
            }.let { if (it is Result.Success) it.data else emptyList() }
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (generation == hotSearchGeneration && selectedHotCategory == category) {
                if (titles.isNotEmpty()) {
                    hotSearches = titles
                    warmedHotSearches[category] = titles
                }
                if (titles.isNotEmpty() && hotWarmJob == null) {
                    hotWarmJob = viewModelScope.launch {
                        runSafely {
                            withContext(ioDispatcher) {
                                core.hotSearch.warm(category) { warmedCategory, items ->
                                    withContext(Dispatchers.Main.immediate) { warmedHotSearches[warmedCategory] = items }
                                }
                            }
                        }
                    }
                }
            }
        } finally {
            if (generation == hotSearchGeneration) isLoadingHotSearches = false
        }
    }

    private fun loadConfig() {
        configJob?.cancel()
        configJob = viewModelScope.launch {
            val result = runSafely { withContext(ioDispatcher) { core.config.load() } }
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (result is Result.Success) configuredSites = result.data.apiSite.values.toList()
            configErrorMessage = when (result) {
                is Result.Success -> null
                is Result.Error -> "资源暂不可用"
            }
        }
    }

    private fun loadSearchHistory() {
        val revision = historyRevision
        viewModelScope.launch {
            val saved = withContext(ioDispatcher) { core.history.searchHistory() }
            if (revision == historyRevision) {
                searchHistory.clear()
                searchHistory.addAll(saved)
            }
        }
    }

    fun retryLoadConfig() {
        loadConfig()
    }

    fun loadCoverFallbackIfPossible(work: VideoWork) {
        coverRequest(work).start()
    }

    private fun coverRequest(work: VideoWork): Deferred<String?> = coverJobs.getOrPut(work.id) {
        val generation = searchGeneration
        viewModelScope.async(start = CoroutineStart.LAZY) {
            try {
                var sources = work.orderedSources
                do {
                    sources = works.firstOrNull { it.id == work.id }?.orderedSources ?: sources
                    for (source in sources) {
                        val key = source.coverKey
                        normalizeCoverUrl(source.vodPic)?.takeIf { it.toHttpUrlOrNull() != null }?.let { return@async it }
                        coverFallbacks[key]?.let { return@async it }
                        if (!attemptedCoverKeys.add(key)) continue
                        val url = coverFallbackPermits.withPermit {
                            runSafely { withContext(ioDispatcher) { core.covers.resolve(source) } }
                                .let { if (it is Result.Success) it.data else null }
                        }?.let(::normalizeCoverUrl)?.takeIf { it.toHttpUrlOrNull() != null }
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        if (url != null) {
                            coverFallbacks[key] = url
                            return@async url
                        }
                    }
                } while (works.firstOrNull { it.id == work.id }?.orderedSources.orEmpty().any { it !in sources })
                null
            } finally {
                if (generation == searchGeneration) coverJobs.remove(work.id)
            }
        }
    }

    fun onKeywordChange(value: String) {
        keyword = value
    }

    fun search(): Boolean = search(keyword)

    fun retrySearch() = search(submittedKeyword)

    private fun search(query: String): Boolean {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return false
        cancelSearch()
        cancelDetailRequests(clearAll = true)
        searchState = SearchState.Loading(trimmed)
        addHistory(trimmed)
        clearPlayback()
        detailVisit = null
        returnWorkId = null
        resourceDetail = null

        searchJob = viewModelScope.launch {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val requestContext = coroutineContext
            val result = runSafely {
                withContext(ioDispatcher) {
                    core.catalog.search(trimmed) { update ->
                        withContext(Dispatchers.Main) {
                            if (requestContext[Job]?.isActive != false) {
                                searchState = SearchState.Loading(trimmed, update)
                            }
                        }
                    }
                }
            }
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            searchState = when (result) {
                is Result.Success -> SearchState.Complete(result.data.copy(keyword = trimmed))
                is Result.Error -> SearchState.Failed(trimmed)
            }
        }
        return true
    }

    private fun cancelCoverLoads() {
        searchGeneration++
        coverJobs.values.forEach { it.cancel() }
        coverJobs.clear()
        attemptedCoverKeys.clear()
    }

    private fun cancelSearch() {
        searchJob?.cancel()
        cancelCoverLoads()
        coverFallbacks.clear()
    }

    fun clearResults() {
        cancelSearch()
        cancelDetailRequests(clearAll = true)
        clearPlayback()
        searchState = null
        detailVisit = null
        returnWorkId = null
        resourceDetail = null
    }

    val playbackBookmark get() = selectedResult?.let { source ->
        val work = selectedWork ?: return@let null
        viewingHistory?.bookmark(work.id, source) ?: recentFor(source)?.bookmark
    }

    private fun recentFor(source: SearchResult) =
        detailVisit?.recent?.takeIf { it.source.coverKey == source.coverKey }

    private fun positionFor(work: VideoWork, source: SearchResult, line: PlaybackSource, index: Int): Long {
        if (viewingHistory?.bookmark(work.id, source) != null) {
            return viewingHistory?.position(work.id, source, line, index) ?: 0
        }
        val episode = line.episodes.getOrNull(index) ?: return 0
        return recentFor(source)?.positions?.get(line.id)?.get(episodePositionKey(episode.name, index)) ?: 0
    }

    val resumeEpisodeIndex: Int get() = fetchResponse?.playSources
        ?.getOrNull(selectedPlaybackSourceIndex)?.resumeEpisodeIndex(playbackBookmark) ?: 0

    val resumePositionMillis: Long get() {
        val source = selectedResult ?: return 0
        val line = fetchResponse?.playSources?.getOrNull(selectedPlaybackSourceIndex) ?: return 0
        return selectedWork?.let { positionFor(it, source, line, resumeEpisodeIndex) } ?: 0
    }

    fun openWork(work: VideoWork) {
        detailVisit = DetailVisit(work)
        returnWorkId = work.id
        returnEpisodeIndex = null
        val available = work.sources.filter { detailRequests.canDefaultTo(it) }
        selectResult(viewingHistory?.preferredSource(work, available) ?: available.firstOrNull() ?: work.sources.first())
    }

    fun selectResult(result: SearchResult, forceRefresh: Boolean = false) {
        if (!forceRefresh && fetchResponse != null && selectedResult?.coverKey == result.coverKey && cachedDetail(result) != null) return
        cancelCoverLoads()
        fetchJob?.cancel()
        if (detailVisit == null) works.firstOrNull { work ->
            work.sources.any { it.coverKey == result.coverKey }
        }?.let { detailVisit = DetailVisit(it) }
        if (recentFor(result) == null) detailVisit = detailVisit?.copy(autoResume = false)
        returnEpisodeIndex = null
        clearPlayback()
        resourceDetail = ResourceDetail.Loading(result)
        val cached = if (forceRefresh) null else cachedDetail(result)
        if (cached != null) {
            applyDetail(result, cached)
            return
        }
        fetchJob = viewModelScope.launch {
            val fetched = detailRequests.requestDetail(result, forceRefresh).await()
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            when (fetched) {
                is Result.Success -> applyDetail(result, fetched.data)
                is Result.Error -> resourceDetail = ResourceDetail.Failed(result)
            }
        }
    }

    private fun applyDetail(source: SearchResult, detail: FetchResponse) {
        val lines = detail.playSources
        val remembered = lines.indexOfFirst { it.id == playbackBookmark?.line }
        val direct = lines.indexOfFirst { line -> line.episodes.all { episode ->
            val path = episode.url.substringBefore('?').substringBefore('#')
            path.endsWith(".m3u8", ignoreCase = true) || path.endsWith(".mp4", ignoreCase = true)
        } }
        resourceDetail = ResourceDetail.Ready(source, detail, if (remembered >= 0) remembered else direct.coerceAtLeast(0))
    }

    fun leaveDetail() {
        detailVisit = null
        resourceDetail = null
        returnEpisodeIndex = null
        cancelDetailRequests()
        clearPlayback()
    }

    fun retryFetch() {
        val current = selectedResult ?: return
        selectResult(current, forceRefresh = true)
    }

    fun selectEpisode(index: Int) {
        val work = selectedWork ?: return
        val source = selectedResult ?: return
        val detail = fetchResponse ?: return
        val line = detail.playSources.getOrNull(selectedPlaybackSourceIndex) ?: return
        if (index !in line.episodes.indices) return
        val actual = source.copy(
            vodName = source.vodName.ifBlank { detail.vodName },
            vodPic = detail.vodPic.ifBlank { source.vodPic },
        )
        val title = detail.vodName.ifBlank { source.vodName }
        val year = detail.vodYear.takeIf { it.toIntOrNull() in 1900..2099 } ?: source.vodYear
        startPlayback(PlaybackSession(work.id, actual, cardSource(work), title, year, line.id, line.episodes,
            index, playbackSession?.takeIf { it.workId == work.id && it.sourceKey == source.coverKey &&
                it.line == line.id && it.index == index }?.let { attemptFor(it)?.positionMillis }
                ?: positionFor(work, source, line, index)))
    }

    fun switchEpisode(session: PlaybackSession, index: Int) {
        if (playbackSession !== session || index !in session.episodes.indices) return
        val line = PlaybackSource(session.line, "", session.episodes)
        val position = viewingHistory?.position(session.workId, session.source, line, index) ?: 0
        startPlayback(session.copy(index = index, positionMillis = position))
    }

    fun retryPlayback(session: PlaybackSession) {
        val attempt = attemptFor(session) ?: return
        startPlayback(session.copy(positionMillis = attempt.positionMillis))
    }

    private fun startPlayback(session: PlaybackSession) {
        activePlayback = PlaybackAttempt(session.copy(attempt = ++nextPlaybackAttempt))
    }

    fun returnFromPlayback(episodeIndex: Int?) {
        returnEpisodeIndex = episodeIndex
        clearPlayback()
    }

    fun clearPlayback() {
        activePlayback = null
    }

    private fun addHistory(item: String) {
        searchHistory.remove(item)
        searchHistory.add(0, item)
        while (searchHistory.size > productDefaults.searchHistoryLimit) {
            searchHistory.removeAt(searchHistory.size - 1)
        }
        historyRevision++
        persistence.enqueue { core.history.addSearchHistory(item) }
    }

    fun removeHistory(item: String) {
        searchHistory.remove(item)
        historyRevision++
        persistence.enqueue { core.history.removeSearchHistory(item) }
    }

    fun clearHistory() {
        searchHistory.clear()
        historyRevision++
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
            return TigerTVViewModel(application.core) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class")
    }
}
