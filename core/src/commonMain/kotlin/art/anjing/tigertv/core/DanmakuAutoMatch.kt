package art.anjing.tigertv.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

enum class DanmakuPhase {
    Search,
    Episodes,
    Track,
    ;

    val label: String
        get() = when (this) {
            Search -> selectionRules.loading.search
            Episodes -> selectionRules.loading.episodes
            Track -> selectionRules.loading.track
        }
}

private fun danmakuErrorSeverity(kind: DanmakuErrorKind): Int = when (kind) {
    DanmakuErrorKind.Restricted -> 4
    DanmakuErrorKind.Timeout -> 3
    DanmakuErrorKind.Unreachable -> 2
    DanmakuErrorKind.Service -> 1
    DanmakuErrorKind.NotFound -> 0
}

data class DanmakuMatch(
    val title: DanmakuTitle,
    val episodes: List<DanmakuEpisode>,
    val episode: DanmakuEpisode,
    val track: DanmakuTrack,
    val episodesIncomplete: Boolean = false,
)

private data class EpisodeMatch(val title: DanmakuTitle, val episodes: List<DanmakuEpisode>, val episode: DanmakuEpisode) {
    fun withTrack(track: DanmakuTrack) = DanmakuMatch(title, episodes, episode, track)
}

private fun shouldReplaceDanmaku(
    current: DanmakuTrack?, currentPriority: Int,
    incoming: DanmakuTrack, incomingPriority: Int, durationMs: Long,
): Boolean {
    if (current == null) return true
    if (durationMs > 0) {
        val aligned = compatibleDuration(current.referenceDurationMs, durationMs)
        val incomingAligned = compatibleDuration(incoming.referenceDurationMs, durationMs)
        if (aligned != incomingAligned) return incomingAligned
    }
    if (shouldUpgradeDanmaku(current, incoming)) return true
    return incomingPriority < currentPriority && !shouldUpgradeDanmaku(incoming, current)
}

suspend fun DanmakuClient.autoMatch(
    query: String,
    year: String,
    episodeLabel: String,
    savedTitle: Long? = null,
    savedEpisode: DanmakuChoice? = null,
    savedAutoEpisode: DanmakuChoice? = null,
    playbackDurationMs: () -> Long = { 0L },
    onPhase: (DanmakuPhase) -> Unit = {},
    onTitles: (List<DanmakuTitle>) -> Unit = {},
    onAutoMatch: (DanmakuChoice) -> Unit = {},
    onMatch: (DanmakuMatch) -> Unit,
) {
    val completed = withTimeoutOrNull(selectionRules.autoTimeoutMs) {
        coroutineScope {
            val stateLock = Mutex()
            var budget = selectionRules.requestBudget
            var lastError: Exception? = null
            var blocked = false
            suspend fun takeBudget(allowBlocked: Boolean = false): Boolean = stateLock.withLock {
                if (budget <= 0 || (blocked && !allowBlocked)) return@withLock false
                budget--
                true
            }
            suspend fun canContinue(): Boolean = stateLock.withLock { budget > 0 && !blocked }
            suspend fun recordError(error: Exception) {
                val kind = classifyDanmakuError(error)
                stateLock.withLock {
                    val currentSeverity = lastError?.let { danmakuErrorSeverity(classifyDanmakuError(it)) } ?: -1
                    if (danmakuErrorSeverity(kind) > currentSeverity) lastError = error
                    blocked = blocked || kind == DanmakuErrorKind.Restricted
                }
            }
            suspend fun clearTransientError() {
                stateLock.withLock {
                    if (!blocked) lastError = null
                }
            }
            suspend fun <T> attempt(call: suspend () -> T): T? = try {
                call()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                recordError(error)
                null
            }
            val season = danmakuSeason(query) ?: danmakuSeason(episodeLabel)
            suspend fun resolve(title: DanmakuTitle): EpisodeMatch? {
                val cached = cachedEpisodes(title.id)
                val episodes = if (cached != null) {
                    cached
                } else {
                    if (!takeBudget()) return null
                    onPhase(DanmakuPhase.Episodes)
                    attempt { episodes(title.id) } ?: return null
                }
                val episode = matchingDanmakuEpisode(episodes, episodeLabel, season) ?: return null
                return EpisodeMatch(title, episodes, episode)
            }
            suspend fun readTrack(id: Long, allowBlocked: Boolean = false): DanmakuTrack? {
                cachedComments(id)?.takeIf { it.comments.isNotEmpty() }?.let { return it }
                if (!takeBudget(allowBlocked)) return null
                onPhase(DanmakuPhase.Track)
                return attempt { commentsAfterCacheMiss(id) }?.takeIf { it.comments.isNotEmpty() }
            }

            if (savedEpisode != null) {
                val (title, episode) = savedEpisode
                val track = readTrack(episode.id)
                if (track != null) {
                    val cachedEps = cachedEpisodes(title.id)?.takeIf { it.isNotEmpty() }
                    val eps = cachedEps ?: listOf(episode)
                    onTitles(listOf(title))
                    onMatch(DanmakuMatch(title, eps, episode, track, episodesIncomplete = cachedEps == null))
                    return@coroutineScope
                }
            }
            if (savedAutoEpisode != null && !blocked &&
                savedAutoEpisode.episode.id != savedEpisode?.episode?.id &&
                (savedTitle == null || savedAutoEpisode.title.id == savedTitle)) {
                val (title, episode) = savedAutoEpisode
                val track = readTrack(episode.id)
                if (track != null) {
                    val cachedEps = cachedEpisodes(title.id)?.takeIf { it.isNotEmpty() }
                    val eps = cachedEps ?: listOf(episode)
                    onTitles(listOf(title))
                    onMatch(DanmakuMatch(title, eps, episode, track, episodesIncomplete = cachedEps == null))
                    return@coroutineScope
                }
            }
            if (savedTitle != null && !blocked) {
                val match = resolve(DanmakuTitle(savedTitle, query, ""))
                if (match != null) {
                    val track = readTrack(match.episode.id)
                    if (track != null) {
                        onTitles(listOf(match.title))
                        onAutoMatch(DanmakuChoice(match.title, match.episode))
                        onMatch(match.withTrack(track))
                        return@coroutineScope
                    }
                }
            }

            val seen = mutableSetOf<Long>()
            if (savedTitle != null) seen.add(savedTitle)
            for (keyword in listOf(query, danmakuSearchKeyword(query)).filter(String::isNotBlank).distinct()) {
                if (!canContinue()) break
                val cachedTitles = cachedSearch(keyword)
                val titles = if (cachedTitles != null) {
                    clearTransientError()
                    cachedTitles
                } else {
                    if (!takeBudget()) break
                    onPhase(DanmakuPhase.Search)
                    val fetched = attempt { search(keyword) }
                    if (fetched != null) clearTransientError()
                    fetched.orEmpty()
                }
                onTitles(titles)
                val candidates = danmakuTitleCandidates(query, titles.filter { seen.add(it.id) }, year, season)
                    .sortedWith(compareBy({ it.first }, { danmakuProbePriority(it.second.source) }))
                var best: DanmakuTrack? = null
                var bestPriority = Int.MAX_VALUE
                var index = 0
                suspend fun probe() {
                    while (true) {
                        val title = stateLock.withLock {
                            if (blocked || budget <= 0 || index >= candidates.size) return
                            candidates[index++].second
                        }
                        val match = resolve(title) ?: continue
                        val track = readTrack(match.episode.id, stateLock.withLock { best == null }) ?: return
                        val priority = danmakuProbePriority(title.source)
                        stateLock.withLock {
                            if (shouldReplaceDanmaku(best, bestPriority, track, priority, playbackDurationMs())) {
                                best = track
                                bestPriority = priority
                                onAutoMatch(DanmakuChoice(title, match.episode))
                                onMatch(match.withTrack(track))
                            }
                        }
                        return
                    }
                }
                while (index < candidates.size && canContinue()) {
                    coroutineScope { repeat(2) { launch { probe() } } }
                }
                if (stateLock.withLock { best != null }) return@coroutineScope
            }
            stateLock.withLock { lastError }?.let { throw it }
        }
    }
    if (completed == null) throw NetworkTimeoutException(selectionRules.autoTimeoutMs)
}
