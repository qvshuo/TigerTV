package art.anjing.tigertv.ui.viewmodel

import android.net.Uri
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import art.anjing.tigertv.TigerTVApplication
import art.anjing.tigertv.core.CoreService
import art.anjing.tigertv.core.ShelfLibrary
import art.anjing.tigertv.core.SourceHealthTracker
import art.anjing.tigertv.core.SHELF_SITE
import art.anjing.tigertv.core.findFallbackEpisode
import art.anjing.tigertv.core.PlaybackHistory
import art.anjing.tigertv.core.normalizeUrl
import art.anjing.tigertv.data.PersistenceQueue
import art.anjing.tigertv.data.normalizeCoverUrl
import art.anjing.tigertv.domain.EpisodeLink
import art.anjing.tigertv.domain.FetchResponse
import art.anjing.tigertv.domain.HotSearchCategory
import art.anjing.tigertv.domain.HotSearchItem
import art.anjing.tigertv.domain.PlaybackSource
import art.anjing.tigertv.domain.RecentPlayback
import art.anjing.tigertv.domain.SearchResponse
import art.anjing.tigertv.domain.SearchResult
import art.anjing.tigertv.domain.VideoWork
import art.anjing.tigertv.core.episodeNumber
import art.anjing.tigertv.domain.preferredLineIndex
import art.anjing.tigertv.domain.workId
import art.anjing.tigertv.ui.player.HlsPlaylistCache
import art.anjing.tigertv.ui.player.mayFilterHls
import art.anjing.tigertv.ui.settings.LibraryPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import art.anjing.tigertv.core.productDefaults
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

class TigerTVViewModel(
    private val core: CoreService,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {

    private enum class LibraryState(val message: String) {
        Idle(""), Loading("正在更新媒体库"), Ready("媒体库已更新"), Failed("无法连接 TigerShelf")
    }

    private var libraryState by mutableStateOf(LibraryState.Idle)
    val libraryStatus get() = libraryState.message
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
        if (value == null) return
        libraryState = LibraryState.Loading
        libraryJob = viewModelScope.launch {
            val result = runSafely { withContext(ioDispatcher) { core.library.refresh(force) } }
            ensureActive()
            libraryState = if (result.isSuccess) LibraryState.Ready else LibraryState.Failed
        }
    }

    fun browseLibrary() {
        clearResults()
        searchState = SearchState.Library("")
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
        if (isLibraryBrowse) searchState = SearchState.Library(query)
    }

    val isLibraryBrowse get() = searchState is SearchState.Library
    val hasResultsSession get() = searchState != null
    val submittedKeyword get() = searchState?.query.orEmpty()
    val isSearching get() = searchState is SearchState.Loading
    val works by derivedStateOf {
        val connected = libraryState != LibraryState.Idle
        val online = when (val state = searchState) {
            is SearchState.Loading -> state.response ?: SearchResponse(state.query, emptyList())
            is SearchState.Complete -> state.response
            is SearchState.Failed -> SearchResponse(state.query, emptyList())
            is SearchState.Library -> SearchResponse(state.query.trim(), emptyList())
            null -> return@derivedStateOf emptyList<VideoWork>()
        }
        if (connected) core.library.merge(online).works else online.works
    }
    val searchErrorMessage get() = when {
        works.isNotEmpty() -> null
        searchState is SearchState.Failed -> "资源暂不可用"
        isLibraryBrowse && libraryState == LibraryState.Failed -> libraryStatus
        else -> null
    }

    private data class DetailVisit(
        val work: VideoWork,
        val recent: RecentPlayback? = null,
        val autoResume: Boolean = recent != null,
    )
    private var detailVisit by mutableStateOf<DetailVisit?>(null)
    private val selectedWork by derivedStateOf {
        val opening = detailVisit?.work ?: return@derivedStateOf null
        val updated = works.firstOrNull { it.id == opening.id }
        if (updated == null) opening
        else if (detailVisit?.recent == null) updated
        else opening.copy(sources = (updated.sources + opening.sources).distinctBy { it.coverKey })
    }
    var returnWorkId by mutableStateOf<String?>(null)
        private set
    private sealed interface DetailReturn {
        data class Episode(val index: Int) : DetailReturn
        data object Resources : DetailReturn
    }

    private var detailReturn by mutableStateOf<DetailReturn?>(null)
    val returnEpisodeIndex get() = (detailReturn as? DetailReturn.Episode)?.index
    val returnToResources get() = detailReturn == DetailReturn.Resources

    fun clearReturnWork() {
        returnWorkId = null
    }

    fun clearReturnEpisode() {
        if (detailReturn is DetailReturn.Episode) detailReturn = null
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

    fun openRecentPlayback(recent: RecentPlayback) {
        val source = recent.source
        val sources = listOf(source, recent.cardSource)
            .filter { it.coverKey == source.coverKey || workId(it) == recent.workId }
            .distinctBy { it.coverKey }
        detailVisit = DetailVisit(VideoWork(recent.workId, source.vodName, sources, source.coverKey), recent)
        resourceDetail = null
        detailReturn = null
        selectResult(source, forceRefresh = true)
    }

    val exactRecentEpisode: Int?
        get() {
            if (isFetching) return null
            val recent = detailVisit?.takeIf { it.autoResume }?.recent ?: return null
            if (selectedResult?.coverKey != recent.source.coverKey) return null
            return fetchResponse?.playSources?.getOrNull(selectedPlaybackSourceIndex)?.bookmarkedIndex(recent.bookmark)
        }

    val recentEpisodeUnavailable get() =
        detailVisit?.autoResume == true && !isFetching && exactRecentEpisode == null

    fun takeExactRecentEpisode(): Int? = exactRecentEpisode.also {
        detailVisit = detailVisit?.copy(autoResume = false)
    }

    fun startRecentPlayback(): Boolean {
        val index = takeExactRecentEpisode() ?: return false
        selectEpisode(index, returnHome = true)
        return playbackSession?.returnHome == true
    }

    val availableSources: List<SearchResult>
        get() = selectedWork?.sources.orEmpty()
    val selectedPlaybackSourceIndex get() = (resourceDetail as? ResourceDetail.Ready)?.lineIndex ?: 0
    val episodes get() = fetchResponse?.playSources?.getOrNull(selectedPlaybackSourceIndex)?.episodes
        ?: emptyList()

    private sealed interface ResourceDetail {
        val source: SearchResult
        data class Loading(override val source: SearchResult, val previous: FetchResponse?) : ResourceDetail
        data class Ready(override val source: SearchResult, val response: FetchResponse, val lineIndex: Int) : ResourceDetail
        data class Failed(override val source: SearchResult, val previous: FetchResponse?) : ResourceDetail
    }

    private var resourceDetail by mutableStateOf<ResourceDetail?>(null)
    val selectedResult get() = resourceDetail?.source
    val fetchResponse get() = (resourceDetail as? ResourceDetail.Ready)?.response
    val detailPreview get() = when (val state = resourceDetail) {
        is ResourceDetail.Ready -> state.response
        is ResourceDetail.Loading -> state.previous
        is ResourceDetail.Failed -> state.previous
        null -> null
    }
    val isFetching get() = resourceDetail is ResourceDetail.Loading
    val fetchErrorMessage get() = if (resourceDetail is ResourceDetail.Failed) "资源加载失败" else null

    private val detailRequests = DetailRequests(viewModelScope) { source ->
        runSafely { withContext(ioDispatcher) { if (source.siteKey == SHELF_SITE) core.library.fetch(source.vodId) else core.catalog.fetch(source) } }
    }

    fun cachedDetail(source: SearchResult): FetchResponse? = detailRequests.cachedDetail(source)

    suspend fun preloadDetails(sources: List<SearchResult>) {
        for (batch in sources.chunked(productDefaults.detailPrefetchConcurrency)) {
            batch.filter { it.resourceId != selectedResult?.resourceId && cachedDetail(it) == null && !detailRequests.hasFailed(it) }
                .map { detailRequests.requestDetail(it) }.awaitAll()
        }
    }

    private data class HlsWarmup(val uri: Uri, val job: Job)
    private var hlsWarmup: HlsWarmup? = null

    fun syncDetailWarmup(episodeUrl: String?) {
        val uri = episodeUrl?.takeIf { it.isNotBlank() }?.let { normalizeUrl(it).toUri() }?.takeIf(::mayFilterHls)
        if (uri == null) {
            val activePlay = playbackSession?.url?.let { normalizeUrl(it).toUri() }
            if (activePlay == null || hlsWarmup?.uri != activePlay) {
                cancelDetailWarmup()
            }
            return
        }
        if (hlsWarmup?.let { it.uri == uri && it.job.isActive } == true) return
        cancelDetailWarmup()
        val job = viewModelScope.launch { HlsPlaylistCache.prefetch(uri) }
        hlsWarmup = HlsWarmup(uri, job)
    }

    private fun cancelDetailWarmup() {
        hlsWarmup?.job?.cancel()
        hlsWarmup = null
    }

    private fun cancelDetailRequests(clearAll: Boolean = false) {
        fetchJob?.cancel()
        detailRequests.cancelPending(clearAll)
    }

    var configErrorMessage by mutableStateOf<String?>(null)
        private set

    val selectedEpisodeIndex get() = playbackSession?.index ?: -1
    val playbackErrorMessage get() = if (activePlayback?.phase == PlaybackPhase.Failed) "无法播放" else null
    val isFallbackingPlayback get() = activePlayback?.phase == PlaybackPhase.Fallbacking

    private enum class PlaybackPhase { Preparing, Playing, Fallbacking, Ended, Failed }
    private class PlaybackAttempt(val session: PlaybackSession, val positions: MutableMap<Int, Long>) {
        var phase by mutableStateOf(PlaybackPhase.Preparing)
        var tried = emptySet<Pair<String, String>>()
        var completed = false
        var positionMillis = session.positionMillis
        var lastDiskSaveAtMillis = -1L
        val startedAtMillis = android.os.SystemClock.elapsedRealtime()
    }
    private val sourceHealth = SourceHealthTracker()
    private var activePlayback by mutableStateOf<PlaybackAttempt?>(null)
    private var nextPlaybackAttempt = 0

    val searchHistory = core.history.searches
    var hotSearches by mutableStateOf<List<HotSearchItem>>(emptyList())
        private set
    val hotSearchCategories: List<HotSearchCategory> = core.hotSearch.categories()
    var selectedHotCategory by mutableStateOf(hotSearchCategories.firstOrNull()?.id.orEmpty())
        private set
    var isLoadingHotSearches by mutableStateOf(false)
        private set

    private val _coverFallbacks = mutableStateMapOf<String, String>()
    val coverFallbacks: Map<String, String> get() = _coverFallbacks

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
        val inheritedDanmaku: Boolean? = null,
        val returnHome: Boolean = false,
        val preferShelf: Boolean = source.siteKey == SHELF_SITE,
    ) {
        val site get() = source.site
        val sourceKey get() = source.coverKey
        val episode get() = episodes[index].name
        val url get() = episodes[index].url
        val nextEpisode get() = episodes.getOrNull(index + 1)?.takeIf {
            val number = episodeNumber(episode)
            !preferShelf || number == null || (source.siteKey == SHELF_SITE && episodeNumber(it.name) == number + 1)
        }
    }

    val playbackSession get() = activePlayback?.session
    private fun attemptFor(session: PlaybackSession) = activePlayback?.takeIf { it.session === session }

    fun playbackPosition(session: PlaybackSession): Long? = attemptFor(session)?.positionMillis

    fun playbackDidStart(session: PlaybackSession) {
        val attempt = attemptFor(session) ?: return
        if (attempt.phase != PlaybackPhase.Preparing) return
        attempt.phase = PlaybackPhase.Playing
        if (session.source.siteKey != SHELF_SITE) {
            sourceHealth.recordSuccess(
                session.source.siteId,
                (android.os.SystemClock.elapsedRealtime() - attempt.startedAtMillis).coerceAtLeast(1L),
            )
        }
        val cardPoster = workCover(session.workId)
        persistence.enqueue {
            core.history.recordPlayback(
                workId = session.workId,
                site = session.site,
                line = session.line,
                episode = session.episode,
                source = session.source,
                index = session.index,
                cardSource = session.display,
                cardPoster = cardPoster,
                uniqueEpisode = session.episode.isNotBlank() && session.episodes.count { it.name == session.episode } == 1,
            )
        }
    }

    fun playbackDidResume(session: PlaybackSession) {
        val attempt = attemptFor(session) ?: return
        if (attempt.phase == PlaybackPhase.Ended) attempt.phase = PlaybackPhase.Playing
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

    fun playbackDidEnd(session: PlaybackSession, autoNext: Boolean = false, danmakuEnabled: Boolean? = null): Boolean {
        val attempt = attemptFor(session) ?: return false
        if (attempt.phase != PlaybackPhase.Playing) return false
        savePlaybackPosition(session, 0, 100)
        attempt.phase = PlaybackPhase.Ended
        if (attempt.completed) return false
        attempt.completed = true
        if (autoNext) {
            val number = episodeNumber(session.episode)
            if (session.nextEpisode != null) {
                switchEpisode(session, session.index + 1, danmakuEnabled)
            } else if (session.preferShelf && number != null) {
                resolveEpisode(attempt, (number + 1).toString(), danmakuEnabled)
            }
        }
        return true
    }

    fun playbackDidFail(session: PlaybackSession) {
        val attempt = attemptFor(session) ?: return
        if (attempt.phase != PlaybackPhase.Preparing && attempt.phase != PlaybackPhase.Playing) return
        if (session.source.siteKey != SHELF_SITE) sourceHealth.recordFailure(session.source.siteId)
        attempt.phase = PlaybackPhase.Fallbacking
        resolveEpisode(attempt)
    }

    private fun resolveEpisode(attempt: PlaybackAttempt, next: String? = null, danmaku: Boolean? = null) {
        val session = attempt.session
        val tried = if (next == null) attempt.tried + (session.sourceKey to session.line) else emptySet()
        val others = sourceHealth.orderCandidates(
            availableSources.filter { it.resourceId != session.source.resourceId },
        ) { it.siteId }
        val candidates = (listOf(session.source) + others).distinctBy { it.resourceId }
        val ordered = if (next == null) candidates else candidates.sortedBy { it.siteKey != SHELF_SITE }
        val phase = attempt.phase
        fun current() = activePlayback === attempt && attempt.phase == phase
        viewModelScope.launch {
            for (candidate in ordered) {
                if (!current()) return@launch
                val local = candidate.siteKey == SHELF_SITE
                if (local && (candidate.coverKey to "library") in tried) continue
                val cached = if (local) null else cachedDetail(candidate)
                val detail = cached ?: detailRequests.requestDetail(candidate).await().getOrNull() ?: continue
                if (!current()) return@launch
                val lines = detail.playSources.filterNot { (candidate.coverKey to it.id) in tried }
                val (line, index) = findFallbackEpisode(next ?: session.episode, lines) ?: continue
                val position = if (next == null) attempt.positionMillis
                    else viewingHistory?.position(session.workId, candidate, line, index) ?: 0L
                resourceDetail = ResourceDetail.Ready(candidate, detail, detail.playSources.indexOf(line))
                startPlayback(session.copy(source = candidate, line = line.id, episodes = line.episodes,
                    title = detail.vodName.ifBlank { candidate.vodName }, year = detail.vodYear.ifBlank { candidate.vodYear },
                    index = index, positionMillis = position, inheritedDanmaku = danmaku ?: session.inheritedDanmaku))
                activePlayback?.tried = tried
                return@launch
            }
            if (current() && next == null) attempt.phase = PlaybackPhase.Failed
        }
    }

    private val coverJobs = mutableMapOf<String, Job>()
    private val coverFallbackPermits = Semaphore(3)
    private val attemptedCoverKeys = mutableSetOf<String>()
    private var searchGeneration = 0

    private var searchJob: Job? = null
    private var fetchJob: Job? = null
    private var configJob: Job? = null
    private var hotSearchJob: Job? = null
    private var hotSearchGeneration = 0
    private var hotWarmJob: Job? = null

    init {
        loadConfig()
        persistence.enqueue { core.history.searchHistory() }
        viewModelScope.launch { core.history.playback.collect { viewingHistory = it } }
        viewModelScope.launch { withContext(ioDispatcher) { core.history.snapshot() } }
    }

    private suspend inline fun <T> runSafely(block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    fun cancelHotSearchWarmup() {
        hotWarmJob?.cancel()
        hotWarmJob = null
    }

    fun selectHotSearchCategory(category: String) {
        if (category == selectedHotCategory || hotSearchCategories.none { it.id == category }) return
        hotWarmJob?.cancel()
        hotWarmJob = null
        hotSearchJob?.cancel()
        hotSearchGeneration++
        hotSearches = core.hotSearch.cachedInMemory(category)
        selectedHotCategory = category
        loadHotSearches()
    }

    fun retryHotSearches() {
        loadHotSearches()
    }

    fun loadHotSearches() {
        val category = selectedHotCategory
        if (category.isEmpty()) return
        hotSearchJob?.cancel()
        val generation = ++hotSearchGeneration
        isLoadingHotSearches = hotSearches.isEmpty()
        hotSearchJob = viewModelScope.launch {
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
                }.getOrNull().orEmpty()
                ensureActive()
                if (generation == hotSearchGeneration && selectedHotCategory == category) {
                    if (titles.isNotEmpty()) hotSearches = titles
                    if (titles.isNotEmpty() && hotWarmJob == null) {
                        hotWarmJob = viewModelScope.launch {
                            runSafely {
                                withContext(ioDispatcher) {
                                    core.hotSearch.warm(category)
                                }
                            }
                        }
                    }
                }
            } finally {
                if (generation == hotSearchGeneration) isLoadingHotSearches = false
            }
        }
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
        coverJobs[work.id] = viewModelScope.launch {
            try {
                var sources = work.orderedSources
                do {
                    sources = works.firstOrNull { it.id == work.id }?.orderedSources ?: sources
                    for (source in sources) {
                        if (source.siteKey == SHELF_SITE) continue
                        val key = source.coverKey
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
                if (generation == searchGeneration) coverJobs.remove(work.id)
            }
        }
    }

    fun onKeywordChange(value: String) {
        keyword = value
    }

    fun search(): Boolean = search(keyword)

    fun retrySearch() {
        if (isLibraryBrowse) configureLibrary(libraryConfig)
        else search(submittedKeyword)
    }

    private fun search(query: String): Boolean {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return false
        clearResults()
        if (!isRefreshingLibrary) libraryConfig?.let { configureLibrary(it, force = false) }
        searchState = SearchState.Loading(trimmed)
        addHistory(trimmed)

        searchJob = viewModelScope.launch {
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
            ensureActive()
            val response = result.getOrNull()
            if (response != null) {
                if (configErrorMessage != null) {
                    runSafely { withContext(ioDispatcher) { core.config.load() } }.getOrNull()?.let {
                        configErrorMessage = null
                    }
                }
                searchState = SearchState.Complete(response)
            } else {
                searchState = SearchState.Failed(trimmed)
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
        _coverFallbacks.clear()
    }

    fun clearResults() {
        cancelSearch()
        cancelDetailRequests(clearAll = true)
        cancelDetailWarmup()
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
        return line.position(recentFor(source)?.positions?.get(line.id), index)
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
        resourceDetail = null
        returnWorkId = work.id
        detailReturn = null
        val available = work.sources.filter { it.siteKey == SHELF_SITE || detailRequests.canDefaultTo(it) }
        val local = available.firstOrNull { it.siteKey == SHELF_SITE }
        val healthyDefault = sourceHealth.orderCandidates(available.filter { it.siteKey != SHELF_SITE }) { it.siteId }.firstOrNull()
        selectResult(local ?: viewingHistory?.preferredSource(work, available) ?: healthyDefault ?: available.firstOrNull() ?: work.sources.first())
    }

    fun selectResult(result: SearchResult, forceRefresh: Boolean = false) {
        if (!forceRefresh && fetchResponse != null && selectedResult?.coverKey == result.coverKey && cachedDetail(result) != null) return
        cancelCoverLoads()
        fetchJob?.cancel()
        if (detailVisit == null) works.firstOrNull { work ->
            work.sources.any { it.coverKey == result.coverKey }
        }?.let { detailVisit = DetailVisit(it) }
        if (recentFor(result) == null) detailVisit = detailVisit?.copy(autoResume = false)
        detailReturn = null
        clearPlayback()
        val previous = detailPreview
        resourceDetail = ResourceDetail.Loading(result, previous)
        val cached = if (forceRefresh || result.siteKey == SHELF_SITE) null else cachedDetail(result)
        if (cached != null) {
            applyDetail(result, cached)
            return
        }
        fetchJob = viewModelScope.launch {
            val fetched = detailRequests.requestDetail(result, forceRefresh).await()
            ensureActive()
            val detail = fetched.getOrNull()
            val fallback = selectedWork?.sources?.firstOrNull { it.siteKey != SHELF_SITE }
            if (detail != null) {
                applyDetail(result, detail)
            }
            else if (result.siteKey == SHELF_SITE && fallback != null && detailVisit?.autoResume != true) selectResult(fallback)
            else resourceDetail = ResourceDetail.Failed(result, previous)
        }
    }

    private fun applyDetail(source: SearchResult, detail: FetchResponse) {
        resourceDetail = ResourceDetail.Ready(source, detail, preferredLineIndex(detail.playSources, playbackBookmark))
    }

    fun leaveDetail() {
        detailVisit = null
        resourceDetail = null
        detailReturn = null
        cancelDetailRequests()
        cancelDetailWarmup()
        clearPlayback()
    }

    fun retryFetch() {
        val current = selectedResult ?: return
        selectResult(current, forceRefresh = true)
    }

    fun selectEpisode(index: Int, returnHome: Boolean = false) {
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
                ?: positionFor(work, source, line, index), returnHome = returnHome))
    }

    fun switchEpisode(session: PlaybackSession, index: Int, inheritedDanmaku: Boolean? = null) {
        val attempt = attemptFor(session) ?: return
        if (index !in session.episodes.indices) return
        attempt.positions[session.index] = attempt.positionMillis
        val line = PlaybackSource(session.line, "", session.episodes)
        val position = attempt.positions[index] ?: viewingHistory?.position(session.workId, session.source, line, index) ?: 0
        startPlayback(session.copy(index = index, positionMillis = position, inheritedDanmaku = inheritedDanmaku), attempt.positions)
    }

    fun replayPlayback(session: PlaybackSession) {
        val attempt = attemptFor(session) ?: return
        if (attempt.phase == PlaybackPhase.Ended) {
            startPlayback(session.copy(positionMillis = 0), attempt.positions)
        }
    }

    fun retryPlayback(session: PlaybackSession) {
        val attempt = attemptFor(session) ?: return
        startPlayback(session.copy(positionMillis = attempt.positionMillis), attempt.positions)
    }

    private fun startPlayback(session: PlaybackSession, positions: MutableMap<Int, Long> = mutableMapOf()) {
        activePlayback = PlaybackAttempt(session.copy(attempt = ++nextPlaybackAttempt), positions)
    }

    fun returnFromPlayback(episodeIndex: Int?) {
        detailReturn = episodeIndex?.let { DetailReturn.Episode(it) }
        clearPlayback()
    }

    fun chooseSourceAfterPlayback() {
        detailReturn = DetailReturn.Resources
        clearPlayback()
    }

    fun clearReturnToResources() {
        if (detailReturn == DetailReturn.Resources) detailReturn = null
    }

    fun clearPlayback() {
        activePlayback = null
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
