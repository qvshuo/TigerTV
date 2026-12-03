package art.anjing.tigertv.core

import art.anjing.tigertv.domain.SearchResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

@Serializable
private data class CoverPage(
    val code: JsonElement = JsonNull,
    val msg: JsonElement = JsonNull,
    val list: List<CoverItem>? = null,
)

@Serializable
private data class CoverItem(
    @SerialName("vod_id") val vodId: JsonElement = JsonNull,
    @SerialName("vod_pic") val vodPic: JsonElement = JsonNull,
)

@Serializable
private data class StoredCover(val url: String, val fetchedAtMillis: Long)

class CoverResolver internal constructor(
    directory: String,
    private val storage: Storage,
    private val catalog: CatalogClient,
    private val clock: () -> Long,
    private val log: suspend (String, Exception) -> Unit,
) {
    private val mutex = Mutex()
    private val semaphore = Semaphore(4)
    private val cachePath = "$directory/cover-fallback-cache.json"
    private val cache = linkedMapOf<String, StoredCover>()
    private val inFlight = mutableMapOf<String, CompletableDeferred<String?>>()
    private var cacheLoaded = false

    suspend fun resolve(source: SearchResult): String? {
        val key = source.coverKey
        lateinit var deferred: CompletableDeferred<String?>
        while (true) {
            var existing: CompletableDeferred<String?>? = null
            mutex.withLock {
                val now = clock()
                if (!cacheLoaded) {
                    loadDiskCache(now)
                    cacheLoaded = true
                }
                cache[key]?.let { entry ->
                    if (now - entry.fetchedAtMillis in 0 until TTL_MS) return entry.url
                    cache.remove(key)
                }
                val pending = inFlight[key]
                if (pending != null && !pending.isCancelled) {
                    existing = pending
                } else {
                    deferred = CompletableDeferred<String?>().also { inFlight[key] = it }
                }
            }
            val waiter = existing ?: break
            try {
                return waiter.await()
            } catch (_: CancellationException) {
                currentCoroutineContext().ensureActive()
            }
        }
        try {
            val url = semaphore.withPermit {
                val vodId = source.vodId
                val raw = catalog.network.get(
                    apiUrl(catalog.resolveSite(source).api, mapOf("ac" to "detail", "ids" to vodId.toString())),
                )
                val page = wireJson.decodeFromString<CoverPage>(raw)
                check(apiInt(page.code, "code") == 1) { (page.msg as? JsonPrimitive)?.contentOrNull?.ifBlank { null } ?: "接口错误" }
                val pic = page.list.orEmpty().firstOrNull { apiInt(it.vodId, "vod_id") == vodId }?.vodPic
                (pic as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let(::normalizeUrl)
            }
            if (url != null) {
                mutex.withLock {
                    val now = clock()
                    cache.entries.removeAll { now - it.value.fetchedAtMillis !in 0 until TTL_MS }
                    cache.remove(key)
                    cache[key] = StoredCover(url, now)
                    while (cache.size > MAX_ENTRIES) cache.remove(cache.keys.first())
                    cacheRead { storage.writeAtomic(cachePath, wireJson.encodeToString(cache)) }
                }
            }
            deferred.complete(url)
            return url
        } catch (e: CancellationException) {
            deferred.cancel(e)
            throw e
        } catch (e: Exception) {
            deferred.complete(null)
            log(source.site, e)
            return null
        } finally {
            if (!deferred.isCompleted) deferred.cancel()
            withContext(NonCancellable) {
                mutex.withLock { if (inFlight[key] === deferred) inFlight.remove(key) }
            }
        }
    }

    private fun loadDiskCache(now: Long) {
        val text = cacheRead { storage.read(cachePath) } ?: return
        val entries = cacheRead { wireJson.decodeFromString<Map<String, StoredCover>>(text) } ?: return
        entries.entries
            .asSequence()
            .filter { (_, entry) -> entry.url.isNotBlank() && now - entry.fetchedAtMillis in 0 until TTL_MS }
            .sortedBy { it.value.fetchedAtMillis }
            .toList()
            .takeLast(MAX_ENTRIES)
            .forEach { (k, v) -> cache[k] = v }
    }

    private companion object {
        const val TTL_MS = 7 * CoreService.DAY
        const val MAX_ENTRIES = 256
    }
}
