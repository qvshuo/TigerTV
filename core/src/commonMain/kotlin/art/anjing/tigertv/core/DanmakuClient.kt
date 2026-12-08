package art.anjing.tigertv.core

import io.ktor.http.URLBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.coroutines.ContinuationInterceptor
import kotlin.math.roundToLong

@Serializable data class DanmakuTitle(val id: Long, val title: String, val source: String)
@Serializable data class DanmakuEpisode(val id: Long, val title: String, val number: String, val season: Int? = null, val seasonId: String = "")
@Serializable data class DanmakuChoice(val title: DanmakuTitle, val episode: DanmakuEpisode, val savedAt: Long = 0L)
data class DanmakuComment(val timeMs: Long, val text: String, val mode: Int, val color: Int)
data class DanmakuTrack(val referenceDurationMs: Long?, val comments: List<DanmakuComment>)

private val danmakuJson = Json { ignoreUnknownKeys = true; isLenient = true }

@Serializable
private data class RawDanmakuResponse(
    val videoDuration: Double? = null,
    val comments: List<RawDanmakuComment> = emptyList(),
)

@Serializable
private data class RawDanmakuComment(
    val p: String? = null,
    val m: String? = null,
)

@Serializable
private data class DanmakuSearchResponse(val success: Boolean = false, val animes: List<DanmakuAnimeItem> = emptyList())

@Serializable
private data class DanmakuAnimeItem(val animeId: Long? = null, val animeTitle: String = "", val source: String = "")

@Serializable
private data class DanmakuBangumiResponse(val success: Boolean = false, val bangumi: DanmakuBangumi? = null)

@Serializable
private data class DanmakuBangumi(
    val animeTitle: String = "",
    val seasons: List<DanmakuSeasonItem> = emptyList(),
    val episodes: List<DanmakuEpisodeItem> = emptyList(),
)

@Serializable
private data class DanmakuSeasonItem(val id: String = "", val name: String = "")

@Serializable
private data class DanmakuEpisodeItem(
    val episodeId: Long? = null,
    val episodeTitle: String = "",
    val episodeNumber: String = "",
    val seasonId: String = "",
)

@Serializable
private data class StoredDanmakuTrack(
    val key: String,
    val d: Long? = null,
    val t: LongArray = LongArray(0),
    val c: IntArray = IntArray(0),
    val x: List<String> = emptyList(),
)

@Serializable
private data class StoredDanmakuSlot(
    val key: String,
    val slot: Int,
    val savedAt: Long,
)

@Serializable
private data class StoredDanmakuIndex(
    val entries: List<StoredDanmakuSlot> = emptyList(),
)

/** Explicit title/episode selection: matching a title does not establish timeline alignment. */
class DanmakuClient internal constructor(
    private val network: Network,
    baseUrl: String,
    private val tracks: DanmakuTrackCache,
    private val log: suspend (String, Exception) -> Unit = { _, _ -> },
    private val ownsCache: Boolean = false,
) {
    constructor(network: Network, baseUrl: String) : this(network, baseUrl, DanmakuTrackCache(::nowMillis), ownsCache = true)
    fun close() {
        if (ownsCache) tracks.close()
    }
    private val base = baseUrl.trimEnd('/')

    private suspend fun <T> withRetry(route: String, block: suspend () -> T): T {
        val maxRetries = selectionRules.retryAttempts.coerceAtLeast(0)
        var attempt = 0
        while (true) {
            try {
                return block()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                log("danmaku:$route#${attempt + 1}", error)
                if (attempt >= maxRetries || !isTransientDanmakuError(error)) throw error
                attempt++
                delay(selectionRules.retryDelayMs)
            }
        }
    }

    private fun searchUrl(keyword: String): String =
        URLBuilder("$base/api/v2/search/anime").apply { parameters.append("keyword", keyword) }.buildString()

    private fun episodesUrl(titleId: Long): String = "$base/api/v2/bangumi/$titleId"

    private fun commentUrl(episodeId: Long): String = "$base/api/v2/comment/$episodeId?format=json&duration=true"

    suspend fun cachedSearch(keyword: String): List<DanmakuTitle>? = tracks.peekSearch(searchUrl(keyword))

    suspend fun cachedEpisodes(titleId: Long): List<DanmakuEpisode>? {
        require(titleId > 0)
        return tracks.peekEpisodes(episodesUrl(titleId))
    }

    suspend fun cachedComments(episodeId: Long): DanmakuTrack? {
        require(episodeId > 0)
        return tracks.peekTrack(commentUrl(episodeId))
    }

    suspend fun search(keyword: String, fresh: Boolean = false): List<DanmakuTitle> {
        val url = searchUrl(keyword)
        return tracks.cachedOrFetchSearch(url, fresh) {
            withRetry("search") {
                val raw = network.get(url, selectionRules.searchTimeoutMs, socketTimeoutMillis = selectionRules.searchTimeoutMs)
                val response = danmakuJson.decodeFromString<DanmakuSearchResponse>(raw)
                if (!response.success) throw DanmakuServiceException("Danmaku search failed")
                response.animes.mapNotNull { item ->
                    val id = item.animeId?.takeIf { it > 0 } ?: return@mapNotNull null
                    DanmakuTitle(id, item.animeTitle, item.source)
                }
            }
        }
    }
    suspend fun episodes(titleId: Long): List<DanmakuEpisode> {
        require(titleId > 0)
        val url = episodesUrl(titleId)
        return tracks.cachedOrFetchEpisodes(url) {
            withRetry("bangumi/$titleId") {
                val raw = network.get(url, selectionRules.episodesTimeoutMs, socketTimeoutMillis = selectionRules.episodesTimeoutMs)
                val response = danmakuJson.decodeFromString<DanmakuBangumiResponse>(raw)
                if (!response.success) throw DanmakuServiceException("Danmaku episodes failed")
                val bangumi = response.bangumi ?: return@withRetry emptyList()
                val workSeason = danmakuSeason(bangumi.animeTitle)
                val seasonById = bangumi.seasons.associate { item ->
                    val n = danmakuSeason(item.name)
                    item.id to (if (bangumi.seasons.size == 1 && n == 1) workSeason ?: n else n)
                }
                bangumi.episodes.mapNotNull { item ->
                    val id = item.episodeId?.takeIf { it > 0 } ?: return@mapNotNull null
                    DanmakuEpisode(
                        id, item.episodeTitle, item.episodeNumber,
                        item.seasonId.takeIf { it.isNotEmpty() }?.let(seasonById::get), item.seasonId,
                    )
                }
            }
        }
    }
    suspend fun comments(episodeId: Long, manual: Boolean = false): DanmakuTrack =
        comments(episodeId, manual, diskChecked = false)

    internal suspend fun commentsAfterCacheMiss(episodeId: Long): DanmakuTrack =
        comments(episodeId, manual = false, diskChecked = true)

    private suspend fun comments(episodeId: Long, manual: Boolean, diskChecked: Boolean): DanmakuTrack {
        require(episodeId > 0)
        val url = commentUrl(episodeId)
        val timeout = if (manual) selectionRules.manualTrackTimeoutMs else selectionRules.trackTimeoutMs
        return tracks.cachedOrFetchTrack(url, manual, diskChecked) {
            withRetry("comment/$episodeId") {
                val text = network.get(url, timeout, socketTimeoutMillis = timeout)
                withContext(Dispatchers.Default) { parseDanmakuTrack(text) }
            }
        }
    }
}

internal class DanmakuTrackCache(
    private val clock: () -> Long,
    private val ttlMillis: Long = selectionRules.trackTtlMs,
    private val maxMemoryEntries: Int = selectionRules.trackMemoryCacheEntries,
    private val storage: Storage? = null,
    private val directory: String? = null,
    private val log: suspend (String, Exception) -> Unit = { _, _ -> },
) {
    private class LruMap<T>(
        private val scope: CoroutineScope,
        private val clock: () -> Long,
        private val ttlMs: Long,
        private val limit: Int,
    ) {
        private class InFlight<T>(val deferred: CompletableDeferred<T>, var job: Job? = null, var waiters: Int = 1)

        private val lock = Mutex()
        private val entries = linkedMapOf<String, Pair<Long, T>>()
        private val generations = linkedMapOf<String, Int>()
        private val inFlight = mutableMapOf<String, InFlight<T>>()

        private fun getLocked(key: String): T? {
            val entry = entries.remove(key)?.takeIf { clock() - it.first in 0 until ttlMs } ?: return null
            entries[key] = entry
            return entry.second
        }

        private fun putLocked(key: String, value: T) {
            entries.remove(key)
            entries[key] = clock() to value
            if (entries.size > limit) entries.remove(entries.keys.first())
        }

        suspend fun peek(key: String): T? = lock.withLock { getLocked(key) }

        suspend fun put(key: String, value: T) {
            lock.withLock { putLocked(key, value) }
        }

        suspend fun dedupe(
            key: String,
            flightKey: String = key,
            fresh: Boolean = false,
            keep: (T) -> Boolean,
            fetch: suspend () -> T,
        ): T {
            if (fresh) {
                val generation = lock.withLock {
                    inFlight.remove(flightKey)
                    val next = (generations.remove(key) ?: 0) + 1
                    generations[key] = next
                    if (generations.size > limit * 4) generations.remove(generations.keys.first())
                    next
                }
                return fetch().also { value ->
                    if (keep(value)) {
                        lock.withLock {
                            if ((generations[key] ?: 0) == generation) putLocked(key, value)
                        }
                    }
                }
            }
            val dispatcher = currentCoroutineContext()[ContinuationInterceptor] ?: Dispatchers.Default
            var joined: InFlight<T>? = null
            var created: InFlight<T>? = null
            lock.withLock {
                getLocked(key)?.let { return it }
                val active = inFlight[flightKey]
                if (active != null && active.job?.isCancelled != true) {
                    active.waiters++
                    joined = active
                } else {
                    val generation = generations[key] ?: 0
                    val deferred = CompletableDeferred<T>()
                    val entry = InFlight(deferred)
                    val job = scope.launch(dispatcher, start = CoroutineStart.LAZY) {
                        try {
                            val value = fetch()
                            if (keep(value)) {
                                lock.withLock {
                                    if ((generations[key] ?: 0) == generation) putLocked(key, value)
                                }
                            }
                            deferred.complete(value)
                        } catch (error: Throwable) {
                            deferred.completeExceptionally(error)
                        } finally {
                            withContext(NonCancellable) {
                                lock.withLock {
                                    if (inFlight[flightKey] === entry) inFlight.remove(flightKey)
                                }
                            }
                        }
                    }
                    job.invokeOnCompletion { cause ->
                        if (!deferred.isCompleted) deferred.completeExceptionally(cause ?: CancellationException("Cancelled"))
                    }
                    entry.job = job
                    inFlight[flightKey] = entry
                    created = entry
                }
            }
            created?.job?.start()
            val flight = joined ?: created!!
            return try {
                flight.deferred.await()
            } finally {
                withContext(NonCancellable) {
                    var cancelJob: Job? = null
                    lock.withLock {
                        flight.waiters--
                        if (flight.waiters <= 0) {
                            if (inFlight[flightKey] === flight) inFlight.remove(flightKey)
                            cancelJob = flight.job
                        }
                    }
                    cancelJob?.cancel()
                }
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val tracks = LruMap<DanmakuTrack>(scope, clock, ttlMillis, maxMemoryEntries)
    private val searches = LruMap<List<DanmakuTitle>>(scope, clock, selectionRules.directoryTtlMs, selectionRules.directoryCacheEntries)
    private val episodes = LruMap<List<DanmakuEpisode>>(scope, clock, selectionRules.directoryTtlMs, selectionRules.directoryCacheEntries)
    private val diskLock = Mutex()
    private val slotCount = selectionRules.diskCacheEntries

    fun close() {
        scope.cancel()
    }

    suspend fun peekSearch(url: String): List<DanmakuTitle>? = searches.peek(url)

    suspend fun peekEpisodes(url: String): List<DanmakuEpisode>? = episodes.peek(url)

    suspend fun peekTrack(url: String): DanmakuTrack? {
        tracks.peek(url)?.let { return it }
        val disk = readDisk(url) ?: return null
        if (disk.comments.isNotEmpty()) tracks.put(url, disk)
        return disk
    }

    suspend fun cachedOrFetchSearch(url: String, fresh: Boolean, fetch: suspend () -> List<DanmakuTitle>): List<DanmakuTitle> =
        searches.dedupe(url, fresh = fresh, keep = { it.isNotEmpty() }, fetch = fetch)

    suspend fun cachedOrFetchEpisodes(url: String, fetch: suspend () -> List<DanmakuEpisode>): List<DanmakuEpisode> =
        episodes.dedupe(url, fresh = false, keep = { it.isNotEmpty() }, fetch = fetch)

    suspend fun cachedOrFetchTrack(url: String, manual: Boolean, diskChecked: Boolean, fetch: suspend () -> DanmakuTrack): DanmakuTrack =
        tracks.dedupe(url, flightKey = if (manual) "$url#manual" else url, fresh = false, keep = { it.comments.isNotEmpty() }) {
            if (!diskChecked) readDisk(url)?.let { return@dedupe it }
            fetch().also { track ->
                if (track.comments.isNotEmpty() && storage != null && directory != null) {
                    scope.launch(Dispatchers.IO) { writeDisk(url, track) }
                }
            }
        }

    private suspend fun readDisk(url: String): DanmakuTrack? {
        val store = storage ?: return null
        val dir = directory ?: return null
        val key = keyHash(url)
        return withContext(Dispatchers.IO) {
            diskLock.withLock {
                try {
                    val index = danmakuJson.decodeFromString<StoredDanmakuIndex>(store.read("$dir/index.json") ?: return@withLock null)
                    val entry = index.entries.firstOrNull { it.key == key } ?: return@withLock null
                    val now = clock()
                    if (now - entry.savedAt !in 0 until ttlMillis) return@withLock null
                    val stored = danmakuJson.decodeFromString<StoredDanmakuTrack>(store.read("$dir/slot-${entry.slot}.json") ?: return@withLock null)
                    if (stored.key != key) return@withLock null
                    if (index.entries.lastOrNull()?.key != key) {
                        val touched = index.entries.filterNot { it.key == key } + entry
                        cacheRead { store.writeAtomic("$dir/index.json", danmakuJson.encodeToString(StoredDanmakuIndex(touched))) }
                    }
                    val count = minOf(stored.t.size, stored.c.size, stored.x.size)
                    val comments = ArrayList<DanmakuComment>(count)
                    for (i in 0 until count) {
                        comments.add(DanmakuComment(stored.t[i], stored.x[i], 1, stored.c[i]))
                    }
                    DanmakuTrack(stored.d, comments)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("danmaku:cache-read", e)
                    null
                }
            }
        }
    }

    private suspend fun writeDisk(url: String, track: DanmakuTrack) {
        val store = storage ?: return
        val dir = directory ?: return
        val key = keyHash(url)
        withContext(Dispatchers.IO) {
            diskLock.withLock {
                try {
                    val current = store.read("$dir/index.json")
                        ?.let { cacheRead { danmakuJson.decodeFromString<StoredDanmakuIndex>(it) } }
                        ?.entries.orEmpty().filter { it.slot in 0 until slotCount }
                    val existing = current.firstOrNull { it.key == key }
                    val used = current.mapTo(mutableSetOf()) { it.slot }
                    val slot = existing?.slot
                        ?: (0 until slotCount).firstOrNull { it !in used }
                        ?: current.firstOrNull()?.slot
                        ?: 0
                    val updated = current.filterNot { it.key == key || it.slot == slot } +
                        StoredDanmakuSlot(key, slot, clock())
                    val count = track.comments.size
                    val times = LongArray(count)
                    val colors = IntArray(count)
                    val texts = ArrayList<String>(count)
                    for (i in 0 until count) {
                        val comment = track.comments[i]
                        times[i] = comment.timeMs
                        colors[i] = comment.color
                        texts.add(comment.text)
                    }
                    val encoded = StoredDanmakuTrack(key, d = track.referenceDurationMs, t = times, c = colors, x = texts)
                    store.writeAtomic("$dir/slot-$slot.json", danmakuJson.encodeToString(encoded))
                    store.writeAtomic("$dir/index.json", danmakuJson.encodeToString(StoredDanmakuIndex(updated)))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("danmaku:cache-write", e)
                }
            }
        }
    }

    private fun keyHash(value: String): String {
        var h1 = -3750763034362895579L
        var h2 = -5790050696662004225L
        for (byte in value.encodeToByteArray()) {
            val v = byte.toLong() and 0xffL
            h1 = (h1 xor v) * 1099511628211L
            h2 = (h2 xor (v + 31L)) * 1099511628211L
        }
        return h1.toULong().toString(16).padStart(16, '0') + h2.toULong().toString(16).padStart(16, '0')
    }
}

internal fun parseDanmakuTrack(text: String): DanmakuTrack {
    val root = danmakuJson.decodeFromString<RawDanmakuResponse>(text)
    fun millis(seconds: Double?): Long? = seconds?.takeIf { it.isFinite() && it >= 0 && it <= 604800 }?.let { (it * 1000).roundToLong() }
    val duration = millis(root.videoDuration)?.takeIf { it > 0 }
    val comments = ArrayList<DanmakuComment>(root.comments.size)
    var sorted = true
    var lastTime = -1L
    for (item in root.comments) {
        val p = item.p ?: continue
        val first = p.indexOf(',')
        if (first <= 0) continue
        val second = p.indexOf(',', first + 1)
        if (second <= first + 1) continue
        if (parseAsciiInt(p, first + 1, second) != 1) continue
        val message = item.m?.takeIf { it.isNotBlank() } ?: continue
        val third = p.indexOf(',', second + 1)
        val colorEnd = if (third >= 0) third else p.length
        val color = parseAsciiInt(p, second + 1, colorEnd)?.takeIf { it in 0..0xFFFFFF } ?: continue
        val time = millis(p.substring(0, first).toDoubleOrNull()) ?: continue
        if (time < lastTime) sorted = false
        lastTime = time
        comments.add(DanmakuComment(time, message, 1, color))
    }
    if (!sorted) comments.sortBy { it.timeMs }
    return DanmakuTrack(duration, comments)
}

private fun parseAsciiInt(text: String, start: Int, end: Int): Int? {
    var i = start
    var j = end
    while (i < j && text[i] <= ' ') i++
    while (j > i && text[j - 1] <= ' ') j--
    if (i >= j || j - i > 9) return null
    var value = 0
    for (k in i until j) {
        val d = text[k] - '0'
        if (d !in 0..9) return null
        value = value * 10 + d
    }
    return value
}
