package art.anjing.tigertv.ui.player

import android.content.Context
import android.net.Uri
import android.os.StatFs
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheEvictor
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.SimpleCache
import java.io.File
import java.util.TreeSet

@OptIn(UnstableApi::class)
internal class ExpiringLruCacheEvictor(
    private val maxBytes: Long,
    private val ttlMillis: Long,
    private val minFreeBytes: Long,
    private val usableSpace: () -> Long,
    private val clock: () -> Long = System::currentTimeMillis,
) : CacheEvictor {
    private val leastRecentlyUsed = TreeSet<CacheSpan> { lhs, rhs ->
        val delta = lhs.lastTouchTimestamp.compareTo(rhs.lastTouchTimestamp)
        if (delta != 0) delta else lhs.compareTo(rhs)
    }
    private var currentSize = 0L
    private var initialized = false

    override fun requiresCacheSpanTouches(): Boolean = true

    override fun onCacheInitialized() {
        initialized = true
    }

    override fun onStartFile(cache: Cache, key: String, position: Long, length: Long) {
        evict(cache, if (length == C.LENGTH_UNSET.toLong()) 0L else length)
    }

    override fun onSpanAdded(cache: Cache, span: CacheSpan) {
        if (leastRecentlyUsed.add(span)) currentSize += span.length
        if (initialized) evict(cache, 0L)
    }

    override fun onSpanRemoved(cache: Cache, span: CacheSpan) {
        if (leastRecentlyUsed.remove(span)) currentSize = (currentSize - span.length).coerceAtLeast(0L)
    }

    override fun onSpanTouched(cache: Cache, oldSpan: CacheSpan, newSpan: CacheSpan) {
        onSpanRemoved(cache, oldSpan)
        onSpanAdded(cache, newSpan)
    }

    fun sweep(cache: Cache) = evict(cache, 0L)

    fun canWrite(): Boolean = effectiveMaxBytes() >= MIN_WRITE_BUDGET_BYTES

    private fun effectiveMaxBytes(): Long =
        minOf(maxBytes, (usableSpace() + currentSize - minFreeBytes).coerceAtLeast(0L))

    private fun evict(cache: Cache, requiredSpace: Long) {
        val now = clock()
        val effectiveMax = effectiveMaxBytes()
        while (leastRecentlyUsed.isNotEmpty()) {
            val oldest = leastRecentlyUsed.first()
            val expired = oldest.lastTouchTimestamp <= 0L || now - oldest.lastTouchTimestamp >= ttlMillis
            val overLimit = currentSize + requiredSpace > effectiveMax
            if (!expired && !overLimit) break
            val before = leastRecentlyUsed.size
            cache.removeSpan(oldest)
            if (leastRecentlyUsed.size == before) break
        }
    }

    private companion object {
        const val MIN_WRITE_BUDGET_BYTES = 16L * 1024 * 1024
    }
}

@OptIn(UnstableApi::class)
internal object MediaDiskCache {
    const val MAX_BYTES = 500L * 1024 * 1024
    const val TTL_MILLIS = 24L * 60 * 60 * 1000
    private const val MIN_FREE_BYTES = 256L * 1024 * 1024
    private const val SWEEP_INTERVAL_MS = 60_000L

    @Volatile private var cache: SimpleCache? = null
    @Volatile private var evictor: ExpiringLruCacheEvictor? = null
    @Volatile private var lastSweepAt = 0L

    private fun ensure(context: Context): Pair<SimpleCache, ExpiringLruCacheEvictor>? {
        cache?.let { activeCache ->
            evictor?.let { return activeCache to it }
        }
        return synchronized(this) {
            val existingCache = cache
            val existingEvictor = evictor
            if (existingCache != null && existingEvictor != null) return@synchronized existingCache to existingEvictor
            try {
                val app = context.applicationContext
                val dir = File(app.cacheDir, "media-cache").apply { mkdirs() }
                val createdEvictor = ExpiringLruCacheEvictor(MAX_BYTES, TTL_MILLIS, MIN_FREE_BYTES, usableSpace = {
                    StatFs(dir.path).availableBytes
                })
                val createdCache = SimpleCache(dir, createdEvictor, StandaloneDatabaseProvider(app))
                cache = createdCache
                evictor = createdEvictor
                createdCache to createdEvictor
            } catch (_: Throwable) {
                null
            }
        }
    }

    private fun sweepIfDue(cache: SimpleCache, evictor: ExpiringLruCacheEvictor) {
        val now = System.currentTimeMillis()
        if (now - lastSweepAt < SWEEP_INTERVAL_MS) return
        synchronized(cache) {
            val current = System.currentTimeMillis()
            if (current - lastSweepAt < SWEEP_INTERVAL_MS) return
            lastSweepAt = current
            evictor.sweep(cache)
        }
    }

    fun isCached(uri: Uri): Boolean {
        val active = cache ?: return false
        return runCatching { active.isCached(uri.toString(), 0L, 1L) }.getOrDefault(false)
    }

    fun wrap(context: Context, upstream: DataSource): DataSource =
        LazyCacheDataSource(context.applicationContext, upstream)

    fun factory(context: Context, upstream: DataSource.Factory): DataSource.Factory =
        DataSource.Factory { wrap(context, upstream.createDataSource()) }

    private class LazyCacheDataSource(
        private val context: Context,
        private val upstream: DataSource,
    ) : DataSource {
        private val listeners = mutableListOf<TransferListener>()
        private val upstreamListeners = mutableSetOf<TransferListener>()
        private var cachedDelegate: CacheDataSource? = null
        private var readOnlyDelegate: CacheDataSource? = null
        private var active: DataSource? = null

        override fun addTransferListener(transferListener: TransferListener) {
            if (transferListener in listeners) return
            listeners += transferListener
            cachedDelegate?.addTransferListener(transferListener)
            readOnlyDelegate?.addTransferListener(transferListener)
            if (active === upstream && upstreamListeners.add(transferListener)) {
                upstream.addTransferListener(transferListener)
            }
        }

        private fun createDelegate(cache: SimpleCache, writable: Boolean): CacheDataSource =
            CacheDataSource.Factory()
                .setCache(cache)
                .setUpstreamDataSourceFactory { upstream }
                .apply { if (!writable) setCacheWriteDataSinkFactory(null) }
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                .createDataSource()
                .also { created -> for (listener in listeners) created.addTransferListener(listener) }

        override fun open(dataSpec: DataSpec): Long {
            val pair = ensure(context)
            if (pair != null) sweepIfDue(pair.first, pair.second)
            val writable = pair != null && synchronized(pair.first) { pair.second.canWrite() }
            if (pair == null || (!writable && !isCached(dataSpec.uri))) {
                for (listener in listeners) {
                    if (upstreamListeners.add(listener)) upstream.addTransferListener(listener)
                }
                active = upstream
                return upstream.open(dataSpec)
            }
            val delegate = if (writable) {
                cachedDelegate ?: createDelegate(pair.first, true).also { cachedDelegate = it }
            } else {
                readOnlyDelegate ?: createDelegate(pair.first, false).also { readOnlyDelegate = it }
            }
            active = delegate
            return delegate.open(dataSpec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            checkNotNull(active) { "DataSource is not open" }.read(buffer, offset, length)

        override fun getUri(): Uri? = active?.uri

        override fun getResponseHeaders(): Map<String, List<String>> = active?.responseHeaders.orEmpty()

        override fun close() {
            try {
                active?.close()
            } finally {
                active = null
            }
        }
    }
}
