package art.anjing.tigertv.ui.viewmodel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import art.anjing.tigertv.core.HistoryStore
import art.anjing.tigertv.core.SHELF_SITE
import art.anjing.tigertv.core.SourceHealthTracker
import art.anjing.tigertv.data.PersistenceQueue
import art.anjing.tigertv.domain.EpisodeLink
import art.anjing.tigertv.domain.FetchResponse
import art.anjing.tigertv.domain.PlaybackBookmark
import art.anjing.tigertv.domain.PlaybackSource
import art.anjing.tigertv.domain.ResourceId
import art.anjing.tigertv.domain.SearchResult
import art.anjing.tigertv.domain.NextEpisode
import art.anjing.tigertv.domain.nextEpisode
import art.anjing.tigertv.domain.hasUniqueName
import art.anjing.tigertv.domain.findFallbackEpisode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal data class PlaybackTarget(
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
    val sourceKey get() = source.resourceId.key
    val episode get() = episodes[index].name
    val url get() = episodes[index].url
    val uniqueEpisode = episodes.hasUniqueName(index)
    val next = nextEpisode(episodes, index, preferShelf, source.siteKey == SHELF_SITE)
}

internal class PlaybackSession(
    private val scope: CoroutineScope,
    private val history: HistoryStore,
    private val persistence: PersistenceQueue,
    private val sourceHealth: SourceHealthTracker,
    private val detailRequests: DetailRequests,
    private val sources: () -> List<SearchResult>,
    private val onlineSources: suspend (SearchResult) -> List<SearchResult>,
    private val workCover: (String) -> String?,
    private val selectLine: (SearchResult, FetchResponse, Int) -> Unit,
) {
    private val positions = mutableMapOf<Int, Long>()
    private var resolving: Job? = null
    enum class NextLookup { Idle, Searching, Unavailable }
    var nextLookup by mutableStateOf(NextLookup.Idle)
        private set
    val findingNext get() = nextLookup == NextLookup.Searching
    val selectedEpisodeIndex get() = current?.index ?: -1
    val errorMessage get() = if (active?.phase == PlaybackPhase.Failed) "无法播放" else null
    val isResolving get() = active?.phase == PlaybackPhase.Resolving

    private enum class PlaybackPhase { Preparing, Playing, Resolving, Ended, Failed }
    private class PlaybackAttempt(val session: PlaybackTarget, val tried: Set<Pair<ResourceId, String>>) {
        var phase by mutableStateOf(PlaybackPhase.Preparing)
        var completionHandled = false
        var positionMillis = session.positionMillis
        var lastDiskSaveAtMillis = -1L
    }
    private var active by mutableStateOf<PlaybackAttempt?>(null)
    private var nextAttempt = 0

    val current get() = active?.session
    private fun attemptFor(session: PlaybackTarget) = active?.takeIf { it.session === session }

    fun position(session: PlaybackTarget): Long? = attemptFor(session)?.positionMillis

    fun started(session: PlaybackTarget) {
        val attempt = attemptFor(session) ?: return
        if (attempt.phase != PlaybackPhase.Preparing) return
        attempt.phase = PlaybackPhase.Playing
        if (session.source.siteKey != SHELF_SITE) {
            sourceHealth.recordSuccess(session.source.siteId)
        }
        val cardPoster = workCover(session.workId)
        persistence.enqueue {
            history.recordPlayback(
                workId = session.workId,
                site = session.site,
                line = session.line,
                episode = session.episode,
                source = session.source,
                index = session.index,
                cardSource = session.display,
                cardPoster = cardPoster,
                uniqueEpisode = session.uniqueEpisode,
            )
        }
    }

    fun resumed(session: PlaybackTarget) {
        val attempt = attemptFor(session) ?: return
        if (attempt.phase == PlaybackPhase.Ended) {
            cancelResolution()
            attempt.phase = PlaybackPhase.Playing
        }
    }

    fun savePosition(
        session: PlaybackTarget,
        positionMillis: Long,
        percent: Int? = null,
        force: Boolean = false,
    ) {
        val attempt = attemptFor(session) ?: return
        if (attempt.phase != PlaybackPhase.Playing || positionMillis < 0) return
        attempt.positionMillis = positionMillis
        val now = android.os.SystemClock.elapsedRealtime()
        val periodic = !force && positionMillis > 0 && percent != 100
        if (periodic && attempt.lastDiskSaveAtMillis >= 0 && now > 0 && now - attempt.lastDiskSaveAtMillis < 30_000L) return
        attempt.lastDiskSaveAtMillis = now
        persistence.enqueue(coalesce = if (periodic) session else null) {
            history.recordPlaybackPosition(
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

    fun ended(session: PlaybackTarget, autoNext: Boolean = false, danmakuEnabled: Boolean? = null): Boolean {
        val attempt = attemptFor(session) ?: return false
        if (attempt.phase != PlaybackPhase.Playing) return false
        savePosition(session, 0, 100)
        attempt.phase = PlaybackPhase.Ended
        if (attempt.completionHandled) return false
        attempt.completionHandled = true
        if (autoNext) advance(session, danmakuEnabled)
        return true
    }

    fun advance(session: PlaybackTarget, danmaku: Boolean?) {
        val attempt = attemptFor(session) ?: return
        if (findingNext || isResolving || attempt.phase == PlaybackPhase.Failed) return
        when (val next = session.next) {
            is NextEpisode.Direct -> switchEpisode(session, session.index + 1, danmaku)
            is NextEpisode.Resolve -> resolveEpisode(attempt, next.number.toString(), danmaku)
            null -> Unit
        }
    }

    fun failed(session: PlaybackTarget) {
        val attempt = attemptFor(session) ?: return
        if (attempt.phase != PlaybackPhase.Preparing && attempt.phase != PlaybackPhase.Playing) return
        if (session.source.siteKey != SHELF_SITE) sourceHealth.recordFailure(session.source.siteId)
        attempt.phase = PlaybackPhase.Resolving
        resolveEpisode(attempt)
    }

    private fun resolveEpisode(attempt: PlaybackAttempt, next: String? = null, danmaku: Boolean? = null) {
        resolving?.cancel()
        nextLookup = if (next == null) NextLookup.Idle else NextLookup.Searching
        val session = attempt.session
        val tried = if (next == null) attempt.tried + (session.source.resourceId to session.line) else emptySet()
        val others = sourceHealth.orderCandidates(
            sources().filter { it.resourceId != session.source.resourceId },
        ) { it.siteId }
        val candidates = (listOf(session.source) + others).distinctBy { it.resourceId }
        val ordered = if (next == null) candidates else candidates.sortedBy { it.siteKey != SHELF_SITE }
        fun isCurrent() = active === attempt && (if (next == null) isResolving else findingNext)
        suspend fun trySources(items: List<SearchResult>): Boolean {
            for (candidate in items) {
                if (!isCurrent()) return false
                val local = candidate.siteKey == SHELF_SITE
                if (local && (candidate.resourceId to "library") in tried) continue
                val cached = if (local) null else detailRequests.cachedDetail(candidate)
                val detail = cached ?: detailRequests.requestDetail(candidate).await().getOrNull() ?: continue
                if (!isCurrent()) return false
                val lines = detail.playSources.filterNot { (candidate.resourceId to it.id) in tried }
                val (line, index) = findFallbackEpisode(next ?: session.episode, lines) ?: continue
                val position = when {
                    next == null -> attempt.positionMillis
                    candidate.resourceId == session.source.resourceId && line.id == session.line &&
                        line.episodes === session.episodes && index in positions -> positions.getValue(index)
                    else -> history.playback.value?.position(session.workId, candidate, line, index) ?: 0L
                }
                selectLine(candidate, detail, detail.playSources.indexOf(line))
                start(session.copy(source = candidate, line = line.id, episodes = line.episodes,
                    title = detail.vodName.ifBlank { candidate.vodName }, year = detail.vodYear.ifBlank { candidate.vodYear },
                    index = index, positionMillis = position, inheritedDanmaku = danmaku ?: session.inheritedDanmaku), tried)
                return true
            }
            return false
        }
        resolving = scope.launch {
            if (trySources(ordered) || !isCurrent()) return@launch
            if (ordered.all { it.siteKey == SHELF_SITE }) {
                val online = onlineSources(session.source)
                if (trySources(sourceHealth.orderCandidates(online) { it.siteId }) || !isCurrent()) return@launch
            }
            if (next == null) attempt.phase = PlaybackPhase.Failed
            else nextLookup = NextLookup.Unavailable
        }
    }

    fun switchEpisode(session: PlaybackTarget, index: Int, inheritedDanmaku: Boolean? = null) {
        val attempt = attemptFor(session) ?: return
        if (index !in session.episodes.indices) return
        positions[session.index] = attempt.positionMillis
        val line = PlaybackSource(session.line, "", session.episodes)
        val position = positions[index] ?: history.playback.value?.position(session.workId, session.source, line, index) ?: 0
        start(session.copy(index = index, positionMillis = position, inheritedDanmaku = inheritedDanmaku))
    }

    fun replay(session: PlaybackTarget) {
        val attempt = attemptFor(session) ?: return
        if (attempt.phase == PlaybackPhase.Ended) {
            start(session.copy(positionMillis = 0))
        }
    }

    fun retry(session: PlaybackTarget) {
        val attempt = attemptFor(session) ?: return
        if (attempt.phase != PlaybackPhase.Failed) return
        attempt.phase = PlaybackPhase.Resolving
        resolving = scope.launch {
            val detail = detailRequests.requestDetail(session.source, refresh = true).await().getOrNull()
            if (active !== attempt) return@launch
            val line = detail?.playSources?.singleOrNull { it.id == session.line }
            val bookmark = PlaybackBookmark(session.line, session.episode, session.index, session.uniqueEpisode)
            val index = line?.bookmarkedIndex(bookmark)
            if (detail == null || line == null || index == null) {
                attempt.phase = PlaybackPhase.Failed
                return@launch
            }
            selectLine(session.source, detail, detail.playSources.indexOf(line))
            start(session.copy(episodes = line.episodes, index = index, positionMillis = attempt.positionMillis))
        }
    }

    fun start(target: PlaybackTarget, tried: Set<Pair<ResourceId, String>> = emptySet()) {
        cancelResolution()
        val previous = current
        if (previous?.workId != target.workId || previous.source.resourceId != target.source.resourceId ||
            previous.line != target.line || previous.episodes !== target.episodes) {
            positions.clear()
        }
        active = PlaybackAttempt(target.copy(attempt = ++nextAttempt), tried)
    }

    private fun cancelResolution() {
        resolving?.cancel()
        resolving = null
        nextLookup = NextLookup.Idle
    }

    fun close() {
        cancelResolution()
        active = null
        positions.clear()
    }
}
