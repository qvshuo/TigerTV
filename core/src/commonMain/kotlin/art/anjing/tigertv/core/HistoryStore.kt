package art.anjing.tigertv.core

import art.anjing.tigertv.domain.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

class HistoryStore internal constructor(
    directory: String,
    private val storage: Storage,
    private val clock: () -> Long,
    private val log: suspend (String, Exception) -> Unit,
) {
    private val historyPath = "$directory/search-history.json"
    private val playedSourcesPath = "$directory/last-played-sources.json"

    private val current = MutableStateFlow<PlaybackHistory?>(null)
    val playback = current.asStateFlow()
    private val currentSearches = MutableStateFlow<List<String>>(emptyList())
    val searches = currentSearches.asStateFlow()

    private class PlaybackRead(val text: String, val stored: PlaybackHistory, val mtime: Long?, val epoch: Long)
    private class HistoryRead(val items: List<String>, val mtime: Long?, val epoch: Long)

    private var lastRead: PlaybackRead? = null
    private var lastHistoryRead: HistoryRead? = null

    private fun readPlayedSources(checkDisk: Boolean = true): PlaybackRead {
        val cached = lastRead
        if (!checkDisk && cached != null && cached.epoch == playbackEpoch) return cached
        val mtime = storage.modifiedAt(playedSourcesPath)
        cached?.takeIf { mtime != null && it.mtime == mtime && it.epoch == playbackEpoch }?.let { return it }
        val text = cacheRead { storage.read(playedSourcesPath) } ?: "{}"
        val stored = cached?.takeIf { it.text == text }?.stored
            ?: cacheRead { wireJson.decodeFromString<PlaybackHistory>(text) }
            ?: PlaybackHistory()
        return PlaybackRead(text, stored, mtime, playbackEpoch).also { lastRead = it }
    }

    suspend fun snapshot(): PlaybackHistory = playbackMutex.withLock {
        val history = readPlayedSources().stored
        current.value = history
        history
    }

    suspend fun removeRecent(item: RecentPlayback) = playbackMutex.withLock {
        val saved = readPlayedSources().stored
        val work = saved.byWork[item.workId] ?: return@withLock
        if (work.recent?.playedAt != item.playedAt) return@withLock
        savePlayedSources(saved.copy(byWork = saved.byWork + (item.workId to work.copy(recent = null))))
    }

    suspend fun rememberRecentPoster(workId: String, url: String) = playbackMutex.withLock {
        val saved = readPlayedSources(checkDisk = false).stored
        val work = saved.byWork[workId] ?: return@withLock
        val recent = work.recent ?: return@withLock
        if (recent.cardPoster == url) return@withLock
        val updated = work.copy(recent = recent.copy(cardPoster = url))
        savePlayedSources(saved.copy(byWork = saved.byWork + (workId to updated)))
    }

    suspend fun recordPlayback(
        workId: String, site: String, line: String, episode: String,
        source: SearchResult, index: Int,
        cardSource: SearchResult = source, cardPoster: String? = null, uniqueEpisode: Boolean? = null,
    ) = playbackMutex.withLock {
        require(workId.isNotBlank() && site.isNotBlank() && line.isNotBlank() && source.site == site)
        val saved = readPlayedSources(checkDisk = false).stored
        val sourceKey = source.resourceId.key
        val owner = saved.ownerId(workId, sourceKey)
        val standalone = if (source.siteKey == SHELF_SITE && sourceKey != owner) saved.byWork[sourceKey] else null
        val work = saved.byWork[owner] ?: standalone
        val bookmark = PlaybackBookmark(line, episode, index, uniqueEpisode)
        val resources = if (work?.resources?.get(sourceKey) == bookmark) work.resources
            else work?.resources.orEmpty() + (sourceKey to bookmark)
        val previous = work?.recent?.takeIf { work.site == site && work.sourceKey == sourceKey }
        val progress = previous?.progressPercent?.takeIf { work.resources[sourceKey] == bookmark }
        val recent = RecentPlaybackMetadata(
            source = source,
            playedAt = clock(),
            progressPercent = progress,
            cardSource = work?.recent?.cardSource ?: cardSource,
            cardPoster = cardPoster ?: work?.recent?.cardPoster,
        )
        val positions = work?.positions.orEmpty().toMutableMap()
        val records = saved.byWork.toMutableMap()
        if (standalone != null) {
            records.remove(sourceKey)
            val local = standalone.positions[sourceKey].orEmpty()
            val merged = positions[sourceKey].orEmpty()
            positions[sourceKey] = (local.keys + merged.keys).associateWith { name ->
                local[name].orEmpty() + merged[name].orEmpty()
            }
        }
        records[owner] = WorkPlayback(site, resources, positions, recent, sourceKey)
        val byWork = pruneWorks(records)
        val updated = saved.copy(recentSite = site, recentSiteKey = source.siteKey, byWork = byWork)
        if (updated != saved) savePlayedSources(updated)
    }

    suspend fun recordPlaybackPosition(
        workId: String, site: String, line: String, episode: String,
        positionMillis: Long, progressPercent: Int? = null, sourceKey: String, index: Int,
    ) = playbackMutex.withLock {
        require(workId.isNotBlank() && site.isNotBlank() && line.isNotBlank() && sourceKey.isNotBlank() && positionMillis >= 0)
        val saved = readPlayedSources(checkDisk = false).stored
        val owner = saved.ownerId(workId, sourceKey)
        val work = saved.byWork[owner] ?: return@withLock
        val bookmark = work.resources[sourceKey]?.takeIf { it.line == line && it.episode == episode && it.index == index }
        val positionKey = episodePositionKey(episode, index, bookmark?.unique)
        val sitePositions = work.positions[sourceKey].orEmpty()
        val priorPosition = sitePositions[line]?.get(positionKey)
        val recent = work.recent
        val updateProgress = recent != null && work.site == site && work.sourceKey == sourceKey && bookmark != null
        val progress = if (updateProgress) progressPercent ?: recent.progressPercent.takeIf { positionMillis == priorPosition }
            else recent?.progressPercent
        if (priorPosition == positionMillis && progress == recent?.progressPercent) return@withLock
        val currentEpisodes = sitePositions[line].orEmpty()
        val positions = if (priorPosition == positionMillis) work.positions else {
            val episodes = LinkedHashMap(currentEpisodes)
            if (priorPosition == null) {
                while (episodes.size >= productDefaults.maxEpisodePositions) episodes.remove(episodes.keys.first())
            }
            episodes[positionKey] = positionMillis
            work.positions + (sourceKey to (sitePositions + (line to episodes)))
        }
        val updated = work.copy(positions = positions, recent = recent?.copy(progressPercent = progress))
        savePlayedSources(saved.copy(byWork = saved.byWork + (owner to updated)))
    }

    private fun pruneWorks(byWork: Map<String, WorkPlayback>): Map<String, WorkPlayback> {
        if (byWork.size <= productDefaults.maxWorkRecords) return byWork
        return byWork.entries.sortedByDescending { it.value.recent?.playedAt ?: 0L }
            .take(productDefaults.maxWorkRecords)
            .associate { it.key to it.value }
    }

    private suspend fun savePlayedSources(saved: PlaybackHistory) {
        try {
            val text = wireJson.encodeToString(saved)
            storage.writeAtomic(playedSourcesPath, text)
            playbackEpoch++
            lastRead = PlaybackRead(text, saved, storage.modifiedAt(playedSourcesPath), playbackEpoch)
            current.value = saved
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("保存播放记录", e)
        }
    }

    suspend fun searchHistory(): List<String> = historyMutex.withLock {
        readHistory().also { currentSearches.value = it }
    }

    private fun readHistory(): List<String> {
        val mtime = storage.modifiedAt(historyPath)
        lastHistoryRead?.takeIf { mtime != null && it.mtime == mtime && it.epoch == historyEpoch }?.let { return it.items }
        val text = cacheRead { storage.read(historyPath) }
        val items = if (text == null) emptyList()
        else cacheRead { wireJson.decodeFromString<List<String>>(text) }.orEmpty().take(productDefaults.searchHistoryLimit)
        lastHistoryRead = HistoryRead(items, mtime, historyEpoch)
        return items
    }

    suspend fun addSearchHistory(item: String) = updateHistory { (listOf(item) + it).distinct() }
    suspend fun removeSearchHistory(item: String) = updateHistory { it.filterNot { saved -> saved == item } }
    suspend fun clearSearchHistory() = updateHistory { emptyList() }

    private suspend fun updateHistory(update: (List<String>) -> List<String>) = historyMutex.withLock {
        val saved = readHistory()
        val updated = update(saved).take(productDefaults.searchHistoryLimit)
        try {
            storage.writeAtomic(historyPath, wireJson.encodeToString(updated))
            historyEpoch++
            lastHistoryRead = HistoryRead(updated, storage.modifiedAt(historyPath), historyEpoch)
            currentSearches.value = updated
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("保存搜索历史", e)
        }
    }

    private companion object {
        val playbackMutex = Mutex()
        val historyMutex = Mutex()
        var playbackEpoch = 0L
        var historyEpoch = 0L
    }
}

@Serializable
@ConsistentCopyVisibility
data class PlaybackHistory internal constructor(
    val recentSite: String? = null,
    internal val byWork: Map<String, WorkPlayback> = emptyMap(),
    internal val recentSiteKey: String? = null,
) {
    internal fun ownerId(workId: String, sourceKey: String): String {
        if (workId != sourceKey) return workId
        return byWork.entries.singleOrNull { it.key != workId && sourceKey in it.value.resources }?.key ?: workId
    }

    private fun record(workId: String, source: SearchResult): WorkPlayback? {
        val key = source.resourceId.key
        val work = byWork[ownerId(workId, key)]
        if (source.siteKey != SHELF_SITE || work?.resources?.containsKey(key) == true) return work
        return byWork[key]
    }

    fun bookmark(workId: String, source: SearchResult): PlaybackBookmark? =
        record(workId, source)?.resources?.get(source.resourceId.key)

    fun position(workId: String, source: SearchResult, line: PlaybackSource, index: Int): Long {
        return line.position(record(workId, source)?.positions?.get(source.resourceId.key)?.get(line.id), index)
    }

    fun cardSource(workId: String): SearchResult? = byWork[workId]?.recent?.cardSource

    fun cardPoster(workId: String): String? = byWork[workId]?.recent?.cardPoster

    fun recent(): List<RecentPlayback> = byWork.mapNotNull { (id, work) ->
        val recent = work.recent ?: return@mapNotNull null
        val resource = work.sourceKey ?: return@mapNotNull null
        val bookmark = work.resources[resource] ?: return@mapNotNull null
        val card = recent.cardSource ?: recent.source
        RecentPlayback(id, recent.source, bookmark, work.positions[resource].orEmpty(),
            recent.progressPercent, recent.playedAt, card, recent.cardPoster)
    }.sortedByDescending { it.playedAt }.take(12)

    fun work(workId: String): WorkPlayback? = byWork[workId]
}

@Serializable
@ConsistentCopyVisibility
data class WorkPlayback internal constructor(
    val site: String,
    val resources: Map<String, PlaybackBookmark>,
    val positions: Map<String, Map<String, Map<String, Long>>> = emptyMap(),
    internal val recent: RecentPlaybackMetadata? = null,
    val sourceKey: String? = null,
)

@Serializable
internal data class RecentPlaybackMetadata(
    val source: SearchResult,
    val playedAt: Long,
    val progressPercent: Int? = null,
    val cardSource: SearchResult? = null,
    val cardPoster: String? = null,
)
