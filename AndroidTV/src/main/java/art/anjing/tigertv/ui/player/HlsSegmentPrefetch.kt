package art.anjing.tigertv.ui.player

import android.net.Uri
import android.os.SystemClock
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.UriUtil
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.hls.playlist.DefaultHlsPlaylistParserFactory
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParserFactory
import androidx.media3.exoplayer.upstream.ParsingLoadable
import art.anjing.tigertv.core.USER_AGENT
import art.anjing.tigertv.core.hlsPrefetchDefaults
import art.anjing.tigertv.core.productDefaults
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Dispatcher
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.coroutines.resume

internal object PlaybackHttp {
    val client: OkHttpClient = OkHttpClient.Builder()
        .dispatcher(Dispatcher().apply {
            maxRequests = 16
            maxRequestsPerHost = 6
        })
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .addInterceptor { chain ->
            var request = chain.request()
            var response = chain.proceed(request)
            var hops = 0
            while (response.code in 300..308 && response.code != 304 && response.code != 305) {
                val location = response.header("Location") ?: break
                val nextUrl = request.url.resolve(location) ?: break
                if (request.url.isHttps && !nextUrl.isHttps) {
                    response.close()
                    throw IOException("Blocked HTTPS downgrade redirect")
                }
                if (++hops > 10) {
                    response.close()
                    throw IOException("Too many redirects")
                }
                val nextBuilder = request.newBuilder().url(nextUrl)
                if (nextUrl.host != request.url.host || nextUrl.port != request.url.port || nextUrl.scheme != request.url.scheme) {
                    nextBuilder.removeHeader("Authorization").removeHeader("Cookie")
                }
                if (response.code == 303 && request.method != "GET" && request.method != "HEAD") {
                    nextBuilder.method("GET", null)
                }
                response.close()
                request = nextBuilder.build()
                response = chain.proceed(request)
            }
            response
        }
        .build()
}

@androidx.annotation.OptIn(UnstableApi::class)
internal class HlsSegmentPrefetch(
    private val upstream: DataSource.Factory,
    private val isCached: (Uri) -> Boolean = { false },
) : HlsPlaylistParserFactory {
    private data class ReadyInfo(val uri: Uri, val headers: Map<String, List<String>>, val contentLength: Long)

    private class StreamingSegment(val uri: Uri, private val onMemoryDelta: (Int) -> Unit = {}) {
        private val lock = ReentrantLock()
        private val condition = lock.newCondition()
        private val chunks = ArrayList<ByteArray>()
        private var totalBytes = 0
        private var residentBytes = 0
        private var released = false
        private var headersReady = false
        private var responseHeaders: Map<String, List<String>> = emptyMap()
        private var expectedLength: Long = C.LENGTH_UNSET.toLong()
        private var resolvedUri: Uri = uri
        private var done = false
        private var failed = false

        fun markReady(resolved: Uri, headers: Map<String, List<String>>, contentLength: Long) {
            lock.withLock {
                resolvedUri = resolved
                responseHeaders = headers
                expectedLength = if (contentLength > 0) contentLength else C.LENGTH_UNSET.toLong()
                headersReady = true
                condition.signalAll()
            }
        }

        fun append(bytes: ByteArray, length: Int) {
            var delta = 0
            lock.withLock {
                if (released) return
                chunks.add(bytes.copyOf(length))
                totalBytes += length
                residentBytes += length
                delta = length
                condition.signalAll()
            }
            if (delta != 0) onMemoryDelta(delta)
        }

        fun complete(success: Boolean) {
            lock.withLock {
                if (success) done = true else failed = true
                condition.signalAll()
            }
        }

        fun releaseMemory() {
            var freed = 0
            lock.withLock {
                released = true
                freed = residentBytes
                residentBytes = 0
                chunks.clear()
                condition.signalAll()
            }
            if (freed != 0) onMemoryDelta(-freed)
        }

        fun isComplete(): Boolean = lock.withLock { done || failed }

        fun awaitHeaders(timeoutMs: Long): ReadyInfo? {
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            lock.withLock {
                while (!headersReady && !failed) {
                    val remaining = deadline - SystemClock.elapsedRealtime()
                    if (remaining <= 0) return null
                    condition.await(remaining, TimeUnit.MILLISECONDS)
                }
                return if (headersReady && !failed) ReadyInfo(resolvedUri, responseHeaders, expectedLength) else null
            }
        }

        fun readSequential(cursor: IntArray, buffer: ByteArray, outOffset: Int, length: Int, closedFlag: () -> Boolean): Int {
            var freed = 0
            val result = lock.withLock {
                while (cursor[0] >= totalBytes && !done && !failed && !released && !closedFlag()) {
                    try {
                        condition.await(200, TimeUnit.MILLISECONDS)
                    } catch (e: InterruptedException) {
                        throw InterruptedIOException().apply { initCause(e) }
                    }
                }
                if (closedFlag() || failed || released) throw IOException("Prefetch stream aborted")
                if (cursor[0] >= totalBytes && done) return@withLock C.RESULT_END_OF_INPUT
                val chunk = chunks[cursor[1]]
                val copy = minOf(length, chunk.size - cursor[2])
                System.arraycopy(chunk, cursor[2], buffer, outOffset, copy)
                cursor[0] += copy
                cursor[2] += copy
                if (cursor[2] >= chunk.size) {
                    freed = chunk.size
                    residentBytes = (residentBytes - chunk.size).coerceAtLeast(0)
                    chunks[cursor[1]] = EMPTY_CHUNK
                    cursor[1]++
                    cursor[2] = 0
                }
                copy
            }
            if (freed != 0) onMemoryDelta(-freed)
            return result
        }
    }

    private class Download(val uri: Uri, val call: Call, val segment: StreamingSegment, val expiresAt: Long) {
        @Volatile var future: Future<*>? = null
    }

    companion object {
        private val EMPTY_CHUNK = ByteArray(0)
        private val MAX_PENDING_BYTES get() = hlsPrefetchDefaults.maxPendingPrefetchBytes.toLong()
        private val prefetchClient = PlaybackHttp.client.newBuilder()
            .callTimeout(hlsPrefetchDefaults.segmentPrefetchTimeoutMs, TimeUnit.MILLISECONDS)
            .build()
        private fun daemonFactory(prefix: String): ThreadFactory {
            val count = AtomicInteger()
            return ThreadFactory { runnable ->
                Thread(runnable, "$prefix-${count.incrementAndGet()}").apply { isDaemon = true }
            }
        }
        private val warmExecutor = Executors.newSingleThreadExecutor(daemonFactory("tigertv-warm"))
        private val sharedPrefetchExecutor = Executors.newFixedThreadPool(
            productDefaults.hlsPrefetchConcurrency,
            daemonFactory("tigertv-prefetch"),
        )
        @Volatile private var warmed: Download? = null

        @Synchronized
        private fun prepareWarmSegment(uri: Uri): Download? {
            val existing = warmed
            if (existing != null && existing.uri == uri && existing.expiresAt > SystemClock.elapsedRealtime() && !existing.call.isCanceled()) return null
            existing?.call?.cancel()
            existing?.future?.cancel(true)
            existing?.segment?.releaseMemory()
            val url = uri.toString().toHttpUrlOrNull() ?: return null
            val request = Request.Builder().url(url).header("User-Agent", USER_AGENT).build()
            val job = Download(
                uri,
                prefetchClient.newCall(request),
                StreamingSegment(uri),
                SystemClock.elapsedRealtime() + hlsPrefetchDefaults.warmSegmentTtlMs,
            )
            warmed = job
            return job
        }

        suspend fun warmSegment(uri: Uri) = suspendCancellableCoroutine<Unit> { continuation ->
            val job = prepareWarmSegment(uri)
            if (job == null) {
                continuation.resume(Unit)
                return@suspendCancellableCoroutine
            }
            continuation.invokeOnCancellation { cancelWarmSegment(job) }
            job.future = warmExecutor.submit {
                val ok = streamDownload(job)
                if (!ok) clearWarmedIfSame(job)
                continuation.resume(Unit)
            }
        }

        @Synchronized
        private fun clearWarmedIfSame(job: Download) {
            if (warmed === job) warmed = null
        }

        @Synchronized
        private fun cancelWarmSegment(job: Download) {
            if (warmed !== job) return
            warmed = null
            job.call.cancel()
            job.future?.cancel(true)
            job.segment.releaseMemory()
        }

        @Synchronized
        fun clearWarmed() {
            val entry = warmed ?: return
            warmed = null
            entry.call.cancel()
            entry.future?.cancel(true)
            entry.segment.releaseMemory()
        }

        @Synchronized
        private fun consumeWarmed(uri: Uri): Download? {
            val entry = warmed ?: return null
            if (entry.uri != uri) return null
            warmed = null
            return if (entry.expiresAt > SystemClock.elapsedRealtime()) entry else {
                entry.call.cancel()
                entry.future?.cancel(true)
                entry.segment.releaseMemory()
                null
            }
        }

        private fun streamDownload(job: Download): Boolean {
            if (job.call.isCanceled()) {
                job.segment.complete(false)
                return false
            }
            val limit = hlsPrefetchDefaults.maxSegmentBytes
            var success = false
            try {
                job.call.execute().use { response ->
                    val body = response.body ?: return false
                    if (response.code != 200 || body.contentLength() > limit) return false
                    job.segment.markReady(response.request.url.toString().toUri(), response.headers.toMultimap(), body.contentLength())
                    val input = body.byteStream()
                    val buffer = ByteArray(64 * 1024)
                    var total = 0
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (total + count > limit || job.call.isCanceled()) return false
                        total += count
                        job.segment.append(buffer, count)
                    }
                    if (total > 0 && !job.call.isCanceled()) success = true
                }
            } catch (_: IOException) {
            } finally {
                job.segment.complete(success)
            }
            return success
        }
    }

    private val parsers = DefaultHlsPlaylistParserFactory()
    private val inFlight = AtomicInteger()
    private val pendingBytes = AtomicLong()
    private val successors = mutableMapOf<Uri, Uri?>()
    private val pending = LinkedHashMap<Uri, Download>()
    private var consuming: Download? = null
    @Volatile private var closed = false

    override fun createPlaylistParser(): ParsingLoadable.Parser<HlsPlaylist> =
        observe(parsers.createPlaylistParser()) { true }

    override fun createPlaylistParser(
        multivariantPlaylist: HlsMultivariantPlaylist,
        previousMediaPlaylist: HlsMediaPlaylist?,
    ): ParsingLoadable.Parser<HlsPlaylist> =
        observe(parsers.createPlaylistParser(multivariantPlaylist, previousMediaPlaylist)) { uri ->
            val alternate = multivariantPlaylist.audios + multivariantPlaylist.videos + multivariantPlaylist.subtitles
            alternate.none { it.url != null } || multivariantPlaylist.variants.any { it.url == uri || it.url.path == uri.path }
        }

    private fun observe(parser: ParsingLoadable.Parser<HlsPlaylist>, main: (Uri) -> Boolean) =
        ParsingLoadable.Parser<HlsPlaylist> { uri, input ->
            parser.parse(uri, input).also { if (it is HlsMediaPlaylist && main(uri)) remember(it) }
        }

    @Synchronized
    private fun remember(playlist: HlsMediaPlaylist) {
        if (closed || !playlist.hasEndTag) return
        var previous: Uri? = null
        for (segment in playlist.segments) {
            val current = UriUtil.resolveToUri(playlist.baseUri, segment.url).takeIf { uri ->
                segment.byteRangeLength == C.LENGTH_UNSET.toLong() &&
                    segment.drmInitData == null &&
                    !segment.hasGapTag && (uri.scheme == "https" || uri.scheme == "http")
            } ?: continue
            if (previous != null) {
                val next = current.takeUnless { it == previous }
                successors[previous] = if (previous !in successors || successors[previous] == next) next else null
            }
            previous = current
        }
        if (previous != null) successors[previous] = null
    }

    @Synchronized
    fun cancelPending() {
        for (job in pending.values) {
            job.call.cancel()
            job.future?.cancel(true)
            job.segment.releaseMemory()
        }
        pending.clear()
    }

    @Synchronized
    fun close() {
        closed = true
        cancelPending()
        consuming?.let {
            it.call.cancel()
            it.future?.cancel(true)
            it.segment.releaseMemory()
        }
        consuming = null
        successors.clear()
    }

    @Synchronized
    private fun removePendingIfSame(uri: Uri, job: Download) {
        if (pending[uri] === job) {
            pending.remove(uri)
            job.segment.releaseMemory()
        }
    }

    @Synchronized
    private fun take(spec: DataSpec): Download? {
        if (closed || spec.uri !in successors || spec.position != 0L || spec.length != C.LENGTH_UNSET.toLong() ||
            spec.httpMethod != DataSpec.HTTP_METHOD_GET || spec.httpRequestHeaders.isNotEmpty()) return null
        val now = SystemClock.elapsedRealtime()
        val queued = pending.remove(spec.uri)?.takeIf {
            if (it.expiresAt > now) true else {
                it.call.cancel()
                it.future?.cancel(true)
                it.segment.releaseMemory()
                false
            }
        }
        val current = queued ?: run {
            cancelPending()
            consumeWarmed(spec.uri)
        }
        consuming = current
        val lookAhead = productDefaults.hlsPrefetchSegments
        val limit = productDefaults.hlsPrefetchConcurrency - if (queued == null) 1 else 0
        val ttlMs = maxOf(60_000L, hlsPrefetchDefaults.warmSegmentTtlMs)
        var uri = spec.uri
        var remaining = lookAhead
        while (remaining-- > 0) {
            val next = successors[uri] ?: break
            if (next == spec.uri || pending.size >= lookAhead || inFlight.get() >= limit ||
                pendingBytes.get() >= MAX_PENDING_BYTES) break
            uri = next
            if (next in pending || isCached(next)) continue
            val url = next.toString().toHttpUrlOrNull() ?: continue
            val request = Request.Builder().url(url).header("User-Agent", USER_AGENT).build()
            val segment = StreamingSegment(next) { delta -> pendingBytes.addAndGet(delta.toLong()) }
            val job = Download(next, prefetchClient.newCall(request), segment, SystemClock.elapsedRealtime() + ttlMs)
            pending[next] = job
            val task = SegmentPrefetchTask(inFlight) {
                if (!streamDownload(job)) removePendingIfSame(next, job)
            }
            job.future = task
            sharedPrefetchExecutor.execute(task)
        }
        return current
    }

    @Synchronized
    private fun finish(job: Download) {
        if (consuming === job) consuming = null
    }

    fun source(): DataSource = object : DataSource {
        private val direct = upstream.createDataSource()
        private val listeners = mutableListOf<TransferListener>()
        private var streaming: StreamingSegment? = null
        private val cursor = IntArray(3)
        private var prefetchedUri: Uri? = null
        private var prefetchedHeaders: Map<String, List<String>>? = null
        private var currentJob: Download? = null
        private var openedSpec: DataSpec? = null
        private var opened = false

        override fun addTransferListener(listener: TransferListener) {
            listeners += listener
            direct.addTransferListener(listener)
        }

        override fun open(dataSpec: DataSpec): Long {
            streaming = null
            cursor.fill(0)
            prefetchedUri = null
            prefetchedHeaders = null
            currentJob = null
            openedSpec = null
            if (closed) throw InterruptedIOException()
            val job = take(dataSpec)
            if (job != null) {
                val ready = try {
                    job.segment.awaitHeaders(4_000)
                } catch (error: InterruptedException) {
                    job.call.cancel()
                    job.future?.cancel(true)
                    job.segment.releaseMemory()
                    cancelPending()
                    finish(job)
                    throw InterruptedIOException().apply { initCause(error) }
                }
                if (closed) {
                    finish(job)
                    throw InterruptedIOException()
                }
                if (ready != null) {
                    streaming = job.segment
                    prefetchedUri = ready.uri
                    prefetchedHeaders = ready.headers
                    currentJob = job
                    openedSpec = dataSpec
                    opened = true
                    for (listener in listeners) {
                        listener.onTransferInitializing(this, dataSpec, true)
                        listener.onTransferStart(this, dataSpec, true)
                    }
                    return ready.contentLength
                }
                job.call.cancel()
                job.future?.cancel(true)
                job.segment.releaseMemory()
                finish(job)
            }
            opened = false
            return direct.open(dataSpec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val active = streaming ?: return direct.read(buffer, offset, length)
            if (length == 0) return 0
            val count = active.readSequential(cursor, buffer, offset, length) { closed }
            if (count > 0) {
                val spec = openedSpec
                if (spec != null) for (listener in listeners) listener.onBytesTransferred(this, spec, true, count)
            }
            return count
        }

        override fun getUri() = prefetchedUri ?: direct.uri
        override fun getResponseHeaders() = prefetchedHeaders ?: direct.responseHeaders
        override fun close() {
            val job = currentJob
            if (job != null && streaming?.isComplete() == false) job.call.cancel()
            streaming?.releaseMemory()
            job?.let(::finish)
            currentJob = null
            val wasOpened = opened
            val spec = openedSpec
            openedSpec = null
            try {
                if (!wasOpened) direct.close()
                else if (spec != null) for (listener in listeners) listener.onTransferEnd(this, spec, true)
            } finally {
                opened = false
                streaming = null
                prefetchedUri = null
                prefetchedHeaders = null
            }
        }
    }
}

internal class SegmentPrefetchTask(
    private val inFlight: AtomicInteger,
    download: Runnable,
) : FutureTask<Unit>(download, Unit) {
    private val claimed = AtomicBoolean()

    init {
        inFlight.incrementAndGet()
    }

    override fun run() {
        if (!claimed.compareAndSet(false, true)) return
        try {
            super.run()
        } finally {
            inFlight.decrementAndGet()
        }
    }

    override fun done() {
        if (claimed.compareAndSet(false, true)) inFlight.decrementAndGet()
    }
}
