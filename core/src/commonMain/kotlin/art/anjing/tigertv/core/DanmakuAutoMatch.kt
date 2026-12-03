package art.anjing.tigertv.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

enum class DanmakuPhase(val label: String) {
    Search("正在匹配弹幕…"),
    Episodes("正在匹配弹幕…"),
    Track("正在加载弹幕…"),
}

data class DanmakuMatch(
    val title: DanmakuTitle,
    val episodes: List<DanmakuEpisode>,
    val episode: DanmakuEpisode,
    val track: DanmakuTrack,
)

private data class EpisodeMatch(val title: DanmakuTitle, val episodes: List<DanmakuEpisode>, val episode: DanmakuEpisode) {
    fun withTrack(track: DanmakuTrack) = DanmakuMatch(title, episodes, episode, track)
}

private fun shouldReplaceDanmaku(
    current: DanmakuTrack?, currentPriority: Int,
    incoming: DanmakuTrack, incomingPriority: Int,
): Boolean {
    if (current == null) return true
    if (shouldUpgradeDanmaku(current, incoming)) return true
    return incomingPriority < currentPriority && !shouldUpgradeDanmaku(incoming, current)
}

suspend fun DanmakuClient.autoMatch(
    query: String, year: String, episodeLabel: String, savedTitle: Long? = null,
    savedEpisode: DanmakuChoice? = null, onPhase: (DanmakuPhase) -> Unit = {},
    onTitles: (List<DanmakuTitle>) -> Unit = {}, onMatch: (DanmakuMatch) -> Unit,
) = withTimeout(selectionRules.autoTimeoutMs) {
    coroutineScope {
        val stateLock = Mutex()
        var budget = selectionRules.requestBudget
        var lastError: Exception? = null
        var blocked = false
        suspend fun takeBudget(allowWhenBlocked: Boolean = false): Boolean = stateLock.withLock {
            if (budget <= 0 || (!allowWhenBlocked && blocked)) return@withLock false
            budget--
            true
        }
        suspend fun canContinue(): Boolean = stateLock.withLock { budget > 0 && !blocked }
        suspend fun <T> attempt(call: suspend () -> T): T? = try {
            call()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            stateLock.withLock {
                lastError = error
                blocked = blocked || error.message in setOf("HTTP 401", "HTTP 403", "HTTP 429")
            }
            null
        }
        val season = danmakuSeason(query) ?: danmakuSeason(episodeLabel)
        suspend fun resolve(title: DanmakuTitle): EpisodeMatch? {
            if (!takeBudget()) return null
            onPhase(DanmakuPhase.Episodes)
            val episodes = attempt { episodes(title.id) } ?: return null
            val episode = matchingDanmakuEpisode(episodes, episodeLabel, season) ?: return null
            return EpisodeMatch(title, episodes, episode)
        }
        suspend fun readTrack(id: Long): DanmakuTrack? =
            attempt { comments(id) }?.takeIf { it.comments.isNotEmpty() }

        if (savedEpisode != null) {
            val (title, episode) = savedEpisode
            takeBudget()
            onPhase(DanmakuPhase.Track)
            val track = readTrack(episode.id)
            if (track != null) {
                onTitles(listOf(title))
                onMatch(DanmakuMatch(title, listOf(episode), episode, track))
                return@coroutineScope
            }
        }
        if (savedTitle != null) {
            val match = resolve(DanmakuTitle(savedTitle, query, ""))
            if (match != null && takeBudget()) {
                onPhase(DanmakuPhase.Track)
                val track = readTrack(match.episode.id)
                if (track != null) {
                    onTitles(listOf(match.title))
                    onMatch(match.withTrack(track))
                    return@coroutineScope
                }
            }
        }

        val seen = mutableSetOf<Long>()
        if (savedTitle != null) seen.add(savedTitle)
        for (keyword in listOf(query, danmakuSearchKeyword(query)).filter(String::isNotBlank).distinct()) {
            if (!takeBudget()) break
            onPhase(DanmakuPhase.Search)
            val titles = attempt { search(keyword) }.orEmpty()
            onTitles(titles)
            val candidates = danmakuTitleCandidates(query, titles.filter { seen.add(it.id) }, year, season)
                .sortedWith(compareBy({ it.first }, { danmakuProbePriority(it.second.source) }))
            var best: DanmakuTrack? = null
            var bestPriority = Int.MAX_VALUE
            var bestRank: Int? = null
            var index = 0
            while (index < candidates.size && canContinue()) {
                val rank = candidates[index].first
                val currentBestRank = stateLock.withLock { bestRank }
                if (currentBestRank != null && rank > currentBestRank) break
                var downloads = 0
                val trackTasks = mutableListOf<Deferred<Unit>>()
                while (downloads < 2 && canContinue() && candidates.getOrNull(index)?.first == rank) {
                    val wave = mutableListOf<DanmakuTitle>()
                    while (wave.size < 2 - downloads && candidates.getOrNull(index)?.first == rank && takeBudget()) {
                        wave += candidates[index++].second
                    }
                    if (wave.isEmpty()) break
                    onPhase(DanmakuPhase.Episodes)
                    val resolved = wave.map { title ->
                        async {
                            val episodeList = attempt { episodes(title.id) } ?: return@async null
                            val episode = matchingDanmakuEpisode(episodeList, episodeLabel, season) ?: return@async null
                            EpisodeMatch(title, episodeList, episode)
                        }
                    }.awaitAll()
                    for (candidate in resolved) {
                        if (candidate == null) continue
                        val shouldLaunch = stateLock.withLock {
                            if (budget <= 0 || (blocked && (downloads > 0 || best != null))) return@withLock false
                            budget--
                            downloads++
                            true
                        }
                        if (!shouldLaunch) continue
                        onPhase(DanmakuPhase.Track)
                        val candidatePriority = danmakuProbePriority(candidate.title.source)
                        trackTasks += async {
                            val track = readTrack(candidate.episode.id) ?: return@async
                            stateLock.withLock {
                                if (shouldReplaceDanmaku(best, bestPriority, track, candidatePriority)) {
                                    best = track
                                    bestPriority = candidatePriority
                                    bestRank = rank
                                    onMatch(candidate.withTrack(track))
                                }
                            }
                        }
                        if (downloads >= 2) break
                    }
                }
                trackTasks.awaitAll()
            }
            if (stateLock.withLock { best != null }) return@coroutineScope
        }
        stateLock.withLock { lastError }?.let { throw it }
    }
}
