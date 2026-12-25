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
import kotlinx.serialization.Serializable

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
    private var dirty = false
    private var pendingWrites = 0
    private var lastFlushAt = 0L
    @kotlin.concurrent.Volatile private var pendingSnapshot: Map<String, StoredCover>? = null

    internal fun flushSync() {
        val snapshot = pendingSnapshot ?: return
        val written = cacheRead {
            storage.writeAtomic(cachePath, wireJson.encodeToString(snapshot))
            true
        } == true
        if (written && pendingSnapshot === snapshot) {
            pendingSnapshot = null
            dirty = false
            pendingWrites = 0
            lastFlushAt = clock()
        }
    }

    private fun flushLocked(now: Long, force: Boolean = false) {
        if (!dirty) return
        if (!force && pendingWrites < 8 && now - lastFlushAt in 0 until 2_000L) return
        val written = cacheRead {
            storage.writeAtomic(cachePath, wireJson.encodeToString(cache))
            true
        } == true
        if (written) {
            dirty = false
            pendingWrites = 0
            pendingSnapshot = null
            lastFlushAt = now
        }
    }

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
            val url = semaphore.withPermit { catalog.cover(source) }
            if (url != null) {
                mutex.withLock {
                    val now = clock()
                    cache.entries.removeAll { now - it.value.fetchedAtMillis !in 0 until TTL_MS }
                    cache.remove(key)
                    cache[key] = StoredCover(url, now)
                    while (cache.size > MAX_ENTRIES) cache.remove(cache.keys.first())
                    dirty = true
                    pendingWrites++
                    pendingSnapshot = LinkedHashMap(cache)
                    flushLocked(now)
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
