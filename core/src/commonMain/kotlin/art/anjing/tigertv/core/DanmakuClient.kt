package art.anjing.tigertv.core

import io.ktor.http.URLBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import kotlin.math.roundToLong

@Serializable data class DanmakuTitle(val id: Long, val title: String, val source: String)
@Serializable data class DanmakuEpisode(val id: Long, val title: String, val number: String, val season: Int? = null, val seasonId: String = "")
@Serializable data class DanmakuChoice(val title: DanmakuTitle, val episode: DanmakuEpisode)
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
private data class StoredDanmakuTrack(
    val d: Long? = null,
    val t: List<Long> = emptyList(),
    val m: List<Int> = emptyList(),
    val c: List<Int> = emptyList(),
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
class DanmakuClient internal constructor(private val network: Network, baseUrl: String, private val tracks: DanmakuTrackCache) {
    constructor(network: Network, baseUrl: String) : this(network, baseUrl, DanmakuTrackCache(::nowMillis))
    private val base = baseUrl.trimEnd('/')
    suspend fun search(keyword: String, fresh: Boolean = false): List<DanmakuTitle> {
        val url = URLBuilder("$base/api/v2/search/anime").apply { parameters.append("keyword", keyword) }.buildString()
        return tracks.cachedOrFetchSearch(url, fresh) {
            val root = Json.parseToJsonElement(network.get(url, selectionRules.searchTimeoutMs)).jsonObject
            check(root["success"]?.jsonPrimitive?.booleanOrNull == true) { "Danmaku search failed" }
            root["animes"]?.jsonArray.orEmpty().mapNotNull { value ->
                val item = value.jsonObject
                val id = item["animeId"]?.jsonPrimitive?.longOrNull ?: return@mapNotNull null
                DanmakuTitle(id, item["animeTitle"]?.jsonPrimitive?.contentOrNull.orEmpty(), item["source"]?.jsonPrimitive?.contentOrNull.orEmpty())
            }
        }
    }
    suspend fun episodes(titleId: Long): List<DanmakuEpisode> {
        require(titleId > 0)
        val url = "$base/api/v2/bangumi/$titleId"
        return tracks.cachedOrFetchEpisodes(url) {
            val root = Json.parseToJsonElement(network.get(url, selectionRules.episodesTimeoutMs)).jsonObject
            check(root["success"]?.jsonPrimitive?.booleanOrNull == true) { "Danmaku episodes failed" }
            val bangumi = root["bangumi"]?.jsonObject ?: return@cachedOrFetchEpisodes emptyList()
            val seasons = bangumi["seasons"]?.jsonArray.orEmpty()
            val workSeason = danmakuSeason(bangumi["animeTitle"]?.jsonPrimitive?.contentOrNull.orEmpty())
            val seasonById = seasons.associate { value ->
                val item = value.jsonObject
                val n = danmakuSeason(item["name"]?.jsonPrimitive?.contentOrNull.orEmpty())
                item["id"]?.jsonPrimitive?.contentOrNull.orEmpty() to
                    (if (seasons.size == 1 && n == 1) workSeason ?: n else n)
            }
            bangumi["episodes"]?.jsonArray.orEmpty().mapNotNull { value ->
                val item = value.jsonObject
                val id = item["episodeId"]?.jsonPrimitive?.longOrNull ?: return@mapNotNull null
                val seasonId = item["seasonId"]?.jsonPrimitive?.contentOrNull.orEmpty()
                DanmakuEpisode(id, item["episodeTitle"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    item["episodeNumber"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    seasonId.takeIf { it.isNotEmpty() }?.let { seasonById[it] }, seasonId)
            }
        }
    }
    suspend fun comments(episodeId: Long, manual: Boolean = false): DanmakuTrack {
        require(episodeId > 0)
        val url = "$base/api/v2/comment/$episodeId?format=json&duration=true"
        val timeout = if (manual) selectionRules.manualTrackTimeoutMs else selectionRules.trackTimeoutMs
        return tracks.cachedOrFetchTrack(url) {
            val text = network.get(url, timeout, socketTimeoutMillis = timeout)
            withContext(Dispatchers.Default) { parseDanmakuTrack(text) }
        }
    }
}

internal class DanmakuTrackCache(
    private val clock: () -> Long,
    private val ttlMillis: Long = 600_000L,
    private val maxMemoryEntries: Int = 12,
    private val storage: Storage? = null,
    private val directory: String? = null,
) {
    constructor(clock: () -> Long) : this(clock, 600_000L, 12, null, null)

    private class LruMap<T>(private val clock: () -> Long, private val ttlMs: Long, private val limit: Int) {
        private val lock = Mutex()
        private val entries = linkedMapOf<String, Pair<Long, T>>()
        private val inFlight = mutableMapOf<String, CompletableDeferred<T>>()

        suspend fun get(key: String): T? = lock.withLock {
            val entry = entries.remove(key)?.takeIf { clock() - it.first in 0 until ttlMs } ?: return@withLock null
            entries[key] = entry
            entry.second
        }

        suspend fun put(key: String, value: T) = lock.withLock {
            entries.remove(key)
            entries[key] = clock() to value
            if (entries.size > limit) entries.remove(entries.keys.first())
        }

        suspend fun dedupe(key: String, fresh: Boolean = false, keep: (T) -> Boolean, fetch: suspend () -> T): T {
            if (fresh) {
                return fetch().also { value -> if (keep(value)) put(key, value) }
            }
            get(key)?.let { return it }
            val existing: CompletableDeferred<T>?
            val created: CompletableDeferred<T>?
            lock.withLock {
                val active = inFlight[key]
                if (active != null && !active.isCancelled) {
                    existing = active
                    created = null
                } else {
                    existing = null
                    created = CompletableDeferred<T>().also { inFlight[key] = it }
                }
            }
            if (existing != null) return existing.await()
            val deferred = created!!
            try {
                val value = fetch()
                if (keep(value)) put(key, value)
                deferred.complete(value)
                return value
            } catch (error: CancellationException) {
                deferred.completeExceptionally(error)
                throw error
            } catch (error: Throwable) {
                deferred.completeExceptionally(error)
                throw error
            } finally {
                withContext(NonCancellable) {
                    lock.withLock { if (inFlight[key] === deferred) inFlight.remove(key) }
                }
            }
        }
    }

    private val tracks = LruMap<DanmakuTrack>(clock, ttlMillis, maxMemoryEntries)
    private val searches = LruMap<List<DanmakuTitle>>(clock, 1_800_000L, 32)
    private val episodes = LruMap<List<DanmakuEpisode>>(clock, 1_800_000L, 32)
    private val diskLock = Mutex()
    private val slotCount = 24

    suspend fun get(url: String): DanmakuTrack? = tracks.get(url)
    suspend fun put(url: String, track: DanmakuTrack) = tracks.put(url, track)

    suspend fun cachedOrFetchSearch(url: String, fresh: Boolean, fetch: suspend () -> List<DanmakuTitle>): List<DanmakuTitle> =
        searches.dedupe(url, fresh, { it.isNotEmpty() }, fetch)

    suspend fun cachedOrFetchEpisodes(url: String, fetch: suspend () -> List<DanmakuEpisode>): List<DanmakuEpisode> =
        episodes.dedupe(url, false, { it.isNotEmpty() }, fetch)

    suspend fun cachedOrFetchTrack(url: String, fetch: suspend () -> DanmakuTrack): DanmakuTrack =
        tracks.dedupe(url, false, { it.comments.isNotEmpty() }) {
            readDisk(url)?.let { return@dedupe it }
            fetch().also { track -> if (track.comments.isNotEmpty()) writeDisk(url, track) }
        }

    private suspend fun readDisk(url: String): DanmakuTrack? {
        val store = storage ?: return null
        val dir = directory ?: return null
        val key = keyHash(url)
        return withContext(Dispatchers.Default) {
            diskLock.withLock {
                runCatching {
                    val index = danmakuJson.decodeFromString<StoredDanmakuIndex>(store.read("$dir/index.json") ?: return@runCatching null)
                    val entry = index.entries.firstOrNull { it.key == key } ?: return@runCatching null
                    if (clock() - entry.savedAt !in 0 until ttlMillis) return@runCatching null
                    val stored = danmakuJson.decodeFromString<StoredDanmakuTrack>(store.read("$dir/slot-${entry.slot}.json") ?: return@runCatching null)
                    val count = minOf(stored.t.size, stored.m.size, stored.c.size, stored.x.size)
                    val comments = ArrayList<DanmakuComment>(count)
                    for (i in 0 until count) {
                        comments.add(DanmakuComment(stored.t[i], stored.x[i], stored.m[i], stored.c[i]))
                    }
                    DanmakuTrack(stored.d, comments)
                }.getOrNull()
            }
        }
    }

    private suspend fun writeDisk(url: String, track: DanmakuTrack) {
        val store = storage ?: return
        val dir = directory ?: return
        val key = keyHash(url)
        withContext(Dispatchers.Default) {
            diskLock.withLock {
                runCatching {
                    val current = store.read("$dir/index.json")
                        ?.let { runCatching { danmakuJson.decodeFromString<StoredDanmakuIndex>(it) }.getOrNull() }
                        ?.entries.orEmpty().filter { it.slot in 0 until slotCount }
                    val existing = current.firstOrNull { it.key == key }
                    val used = current.mapTo(mutableSetOf()) { it.slot }
                    val slot = existing?.slot
                        ?: (0 until slotCount).firstOrNull { it !in used }
                        ?: current.minByOrNull { it.savedAt }?.slot
                        ?: 0
                    val updated = current.filterNot { it.key == key || it.slot == slot } +
                        StoredDanmakuSlot(key, slot, clock())
                    val encoded = StoredDanmakuTrack(
                        d = track.referenceDurationMs,
                        t = track.comments.map { it.timeMs },
                        m = track.comments.map { it.mode },
                        c = track.comments.map { it.color },
                        x = track.comments.map { it.text },
                    )
                    store.writeAtomic("$dir/slot-$slot.json", danmakuJson.encodeToString(encoded))
                    store.writeAtomic("$dir/index.json", danmakuJson.encodeToString(StoredDanmakuIndex(updated)))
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
    for (item in root.comments) {
        val p = item.p ?: continue
        val first = p.indexOf(',')
        if (first <= 0) continue
        val second = p.indexOf(',', first + 1)
        if (second <= first + 1) continue
        val third = p.indexOf(',', second + 1)
        val time = millis(p.substring(0, first).toDoubleOrNull()) ?: continue
        val message = item.m?.takeIf { it.isNotBlank() } ?: continue
        val mode = p.substring(first + 1, second).trim().toIntOrNull() ?: continue
        val colorEnd = if (third >= 0) third else p.length
        val color = p.substring(second + 1, colorEnd).trim().toIntOrNull()?.takeIf { it in 0..0xFFFFFF } ?: continue
        comments.add(DanmakuComment(time, message, mode, color))
    }
    comments.sortBy { it.timeMs }
    return DanmakuTrack(duration, comments)
}
