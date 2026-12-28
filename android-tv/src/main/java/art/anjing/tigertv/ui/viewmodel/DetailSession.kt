package art.anjing.tigertv.ui.viewmodel

import android.net.Uri
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.core.net.toUri
import art.anjing.tigertv.core.HistoryStore
import art.anjing.tigertv.core.PlaybackHistory
import art.anjing.tigertv.core.SHELF_SITE
import art.anjing.tigertv.core.SourceHealthTracker
import art.anjing.tigertv.core.normalizeUrl
import art.anjing.tigertv.core.preferredSource
import art.anjing.tigertv.core.productDefaults
import art.anjing.tigertv.data.PersistenceQueue
import art.anjing.tigertv.domain.FetchResponse
import art.anjing.tigertv.domain.PlaybackSource
import art.anjing.tigertv.domain.RecentPlayback
import art.anjing.tigertv.domain.ResourceId
import art.anjing.tigertv.domain.SearchResult
import art.anjing.tigertv.domain.VideoWork
import art.anjing.tigertv.domain.preferredLineIndex
import art.anjing.tigertv.domain.workId
import art.anjing.tigertv.ui.player.HlsPlaylistCache
import art.anjing.tigertv.ui.player.mayFilterHls
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal class DetailSession(
    private val scope: CoroutineScope,
    private val detailRequests: DetailRequests,
    history: HistoryStore,
    persistence: PersistenceQueue,
    private val works: () -> List<VideoWork>,
    onlineSources: suspend (SearchResult) -> List<SearchResult>,
    private val historySnapshot: () -> PlaybackHistory?,
    private val cancelCoverLoads: (String?) -> Unit,
    workCover: (String) -> String?,
) {
    private val viewingHistory get() = historySnapshot()
    private var fetchJob: Job? = null
    private var prefetchJob: Job? = null

    private enum class Opening { Default, Manual, Resume }
    private data class DetailVisit(
        val work: VideoWork,
        val recent: RecentPlayback? = null,
        val online: List<SearchResult> = emptyList(),
        val opening: Opening = if (recent == null) Opening.Default else Opening.Resume,
    )
    private var detailVisit by mutableStateOf<DetailVisit?>(null)
    private val selectedWork by derivedStateOf {
        val opening = detailVisit?.work ?: return@derivedStateOf null
        val results = works()
        val updated = results.firstOrNull { it.id == opening.id }
            ?: results.firstOrNull { work -> work.sources.any { it.resourceId.key == opening.id } }
        if (updated == null) opening
        else if (detailVisit?.recent == null) updated
        else opening.copy(sources = (updated.sources + opening.sources).distinctBy { it.resourceId })
    }
    var returnWorkId by mutableStateOf<String?>(null)
        private set
    sealed interface DetailReturn {
        data class Episode(val index: Int) : DetailReturn
        data object Resources : DetailReturn
    }

    var detailReturn by mutableStateOf<DetailReturn?>(null)
        private set

    fun clearReturnWork() {
        returnWorkId = null
    }

    fun clearDetailReturn() {
        detailReturn = null
    }

    fun openRecentPlayback(recent: RecentPlayback) {
        val source = recent.source
        val sources = listOf(source, recent.cardSource)
            .filter { it.resourceId == source.resourceId || it.resourceId.key == recent.workId || workId(it) == recent.workId }
            .distinctBy { it.resourceId }
        detailVisit = DetailVisit(VideoWork(recent.workId, source.vodName, sources, source.resourceId.key), recent)
        resourceDetail = null
        detailReturn = null
        load(source, Opening.Resume, refresh = true)
    }

    val exactRecentEpisode: Int?
        get() {
            if (isFetching) return null
            val recent = detailVisit?.takeIf { it.opening == Opening.Resume }?.recent ?: return null
            if (selectedResult?.resourceId != recent.source.resourceId) return null
            return fetchResponse?.playSources?.getOrNull(selectedPlaybackSourceIndex)?.bookmarkedIndex(recent.bookmark)
        }

    val recentEpisodeUnavailable get() =
        detailVisit?.opening == Opening.Resume && resourceDetail is ResourceDetail.Ready && exactRecentEpisode == null

    fun takeExactRecentEpisode(): Int? = exactRecentEpisode.also {
        detailVisit = detailVisit?.copy(opening = Opening.Manual)
    }

    fun startRecentPlayback(): Boolean {
        val index = takeExactRecentEpisode() ?: return false
        selectEpisode(index, returnHome = true)
        return playback.current?.returnHome == true
    }

    val availableSources: List<SearchResult>
        get() {
            val sources = selectedWork?.sources.orEmpty()
            val online = detailVisit?.online.orEmpty()
            return if (online.isEmpty()) sources else (sources + online).distinctBy { it.resourceId }
        }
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

    fun cachedDetail(source: SearchResult): FetchResponse? = detailRequests.cachedDetail(source)

    private suspend fun preloadDetails(sources: List<SearchResult>) = coroutineScope {
        val pending = sources.iterator()
        repeat(minOf(sources.size, productDefaults.detailPrefetchConcurrency)) {
            launch {
                while (pending.hasNext()) {
                    val item = pending.next()
                    if (cachedDetail(item) == null && !detailRequests.hasFailed(item)) {
                        detailRequests.requestDetail(item, prefetch = true).await()
                    }
                }
            }
        }
    }

    private data class HlsWarmup(val uri: Uri, val job: Job)
    private var hlsWarmup: HlsWarmup? = null

    fun syncDetailWarmup(episodeUrl: String?) {
        val uri = episodeUrl?.takeIf { it.isNotBlank() }?.let { normalizeUrl(it).toUri() }?.takeIf(::mayFilterHls)
        if (uri == null) {
            val activePlay = playback.current?.url?.let { normalizeUrl(it).toUri() }
            if (activePlay == null || hlsWarmup?.uri != activePlay) {
                cancelDetailWarmup()
            }
            return
        }
        if (hlsWarmup?.let { it.uri == uri && it.job.isActive } == true) return
        cancelDetailWarmup()
        val job = scope.launch { HlsPlaylistCache.prefetch(uri) }
        hlsWarmup = HlsWarmup(uri, job)
    }

    private fun cancelDetailWarmup() {
        hlsWarmup?.job?.cancel()
        hlsWarmup = null
    }

    private val sourceHealth = SourceHealthTracker()
    internal val playback = PlaybackSession(
        scope, history, persistence, sourceHealth, detailRequests,
        sources = { availableSources },
        onlineSources = { local ->
            val visit = detailVisit
            val sources = onlineSources(local)
            if (visit != null && detailVisit === visit && sources.isNotEmpty()) {
                detailVisit = visit.copy(online = sources)
            }
            sources
        },
        workCover = workCover,
        selectLine = { source, detail, lineIndex ->
            resourceDetail = ResourceDetail.Ready(source, detail, lineIndex)
        },
    )

    val playbackBookmark get() = selectedResult?.let { source ->
        val work = selectedWork ?: return@let null
        if (detailVisit?.opening == Opening.Resume) recentFor(source)?.bookmark
        else viewingHistory?.bookmark(work.id, source) ?: recentFor(source)?.bookmark
    }

    private fun recentFor(source: SearchResult) =
        detailVisit?.recent?.takeIf { it.source.resourceId == source.resourceId }

    private fun positionFor(work: VideoWork, source: SearchResult, line: PlaybackSource, index: Int): Long {
        val history = viewingHistory
        if (history?.bookmark(work.id, source) != null) return history.position(work.id, source, line, index)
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
        load(viewingHistory.preferredSource(work, available, sourceHealth), Opening.Default)
    }

    fun selectResult(result: SearchResult) = load(result, Opening.Manual)

    private fun load(
        result: SearchResult,
        opening: Opening,
        refresh: Boolean = false,
        tried: Set<ResourceId> = emptySet(),
    ) {
        if (!refresh && fetchResponse != null && selectedResult?.resourceId == result.resourceId && cachedDetail(result) != null) return
        cancelCoverLoads(if (refresh) null else selectedWork?.id)
        fetchJob?.cancel()
        if (detailVisit == null) works().firstOrNull { work ->
            work.sources.any { it.resourceId == result.resourceId }
        }?.let { detailVisit = DetailVisit(it) }
        detailVisit = detailVisit?.copy(opening = opening)
        detailReturn = null
        playback.close()
        val previous = detailPreview
        resourceDetail = ResourceDetail.Loading(result, previous)
        if (prefetchJob == null) prefetchJob = scope.launch {
            snapshotFlow {
                if (isFetching || playback.current != null) emptyList()
                else availableSources.filter { it.resourceId != selectedResult?.resourceId }
            }.collectLatest { preloadDetails(it) }
        }
        val cached = if (refresh || result.siteKey == SHELF_SITE) null else cachedDetail(result)
        if (cached != null) {
            applyDetail(result, cached)
            return
        }
        fetchJob = scope.launch {
            val fetched = detailRequests.requestDetail(result, refresh).await()
            ensureActive()
            val detail = fetched.getOrNull()
            val work = selectedWork
            if (opening == Opening.Default && work != null && detail?.playSources.isNullOrEmpty()) {
                val attempted = tried + result.resourceId
                val available = work.sources.filter { it.resourceId !in attempted && detailRequests.canDefaultTo(it) }
                if (available.isNotEmpty()) {
                    load(viewingHistory.preferredSource(work, available, sourceHealth), Opening.Default, tried = attempted)
                    return@launch
                }
            }
            if (detail != null) applyDetail(result, detail)
            else resourceDetail = ResourceDetail.Failed(result, previous)
        }
    }

    private fun applyDetail(source: SearchResult, detail: FetchResponse) {
        resourceDetail = ResourceDetail.Ready(source, detail, preferredLineIndex(detail.playSources, playbackBookmark))
    }

    fun leaveDetail(clearAll: Boolean = false) {
        if (clearAll) returnWorkId = null
        detailVisit = null
        resourceDetail = null
        detailReturn = null
        fetchJob?.cancel()
        prefetchJob?.cancel()
        prefetchJob = null
        detailRequests.cancelPending(clearAll)
        cancelDetailWarmup()
        playback.close()
    }

    fun retryFetch() {
        val current = selectedResult ?: return
        load(current, detailVisit?.opening ?: Opening.Manual, refresh = true)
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
        playback.start(PlaybackTarget(work.id, actual, viewingHistory?.cardSource(work.id) ?: work.displaySource, title, year, line.id, line.episodes,
            index, playback.current?.takeIf { it.workId == work.id && it.sourceKey == source.resourceId.key &&
                it.line == line.id && it.index == index }?.let { playback.position(it) }
                ?: positionFor(work, source, line, index), returnHome = returnHome))
    }

    fun returnFromPlayback() {
        detailReturn = playback.current?.index?.let { DetailReturn.Episode(it) }
        playback.close()
    }

    fun chooseSourceAfterPlayback() {
        detailReturn = DetailReturn.Resources
        playback.close()
    }
}
