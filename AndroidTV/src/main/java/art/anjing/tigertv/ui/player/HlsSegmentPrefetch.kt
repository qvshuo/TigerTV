package art.anjing.tigertv.ui.player

import android.net.Uri
import android.os.SystemClock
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
import okhttp3.Call
import okhttp3.Dispatcher
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal object PlaybackHttp {
    val client: OkHttpClient = OkHttpClient.Builder()
        .dispatcher(Dispatcher().apply {
            maxRequests = 16
            maxRequestsPerHost = 6
        })
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followSslRedirects(false)
        .build()
}

@androidx.annotation.OptIn(UnstableApi::class)
internal class HlsSegmentPrefetch(private val upstream: DataSource.Factory) : HlsPlaylistParserFactory {
    private data class ReadyInfo(val uri: Uri, val headers: Map<String, List<String>>, val contentLength: Long)

    private class StreamingSegment(val uri: Uri) {
        private val lock = ReentrantLock()
        private val condition = lock.newCondition()
        private val chunks = ArrayList<ByteArray>()
        private var totalBytes = 0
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
            lock.withLock {
                chunks.add(bytes.copyOf(length))
                totalBytes += length
                condition.signalAll()
            }
        }

        fun complete(success: Boolean) {
            lock.withLock {
                if (success) done = true else failed = true
                condition.signalAll()
            }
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
            lock.withLock {
                while (cursor[0] >= totalBytes && !done && !failed && !closedFlag()) {
                    condition.await(200, TimeUnit.MILLISECONDS)
                }
                if (closedFlag() || failed) throw IOException("Prefetch stream aborted")
                if (cursor[0] >= totalBytes && done) return C.RESULT_END_OF_INPUT
                val chunk = chunks[cursor[1]]
                val copy = minOf(length, chunk.size - cursor[2])
                System.arraycopy(chunk, cursor[2], buffer, outOffset, copy)
                cursor[0] += copy
                cursor[2] += copy
                if (cursor[2] >= chunk.size) {
                    cursor[1]++
                    cursor[2] = 0
                }
                return copy
            }
        }
    }

    private class Download(val uri: Uri, val call: Call, val segment: StreamingSegment, val expiresAt: Long)

    companion object {
        private val prefetchClient = PlaybackHttp.client.newBuilder().callTimeout(10, TimeUnit.SECONDS).build()
        private val warmExecutor = Executors.newSingleThreadExecutor()
        @Volatile private var warmed: Download? = null

        @Synchronized
        fun warmSegment(uri: Uri) {
            val existing = warmed
            if (existing != null && existing.uri == uri && existing.expiresAt > SystemClock.elapsedRealtime()) return
            existing?.call?.cancel()
            val url = uri.toString().toHttpUrlOrNull() ?: return
            val request = Request.Builder().url(url).header("User-Agent", USER_AGENT).build()
            val job = Download(uri, prefetchClient.newCall(request), StreamingSegment(uri), SystemClock.elapsedRealtime() + 60_000)
            warmed = job
            warmExecutor.execute { streamDownload(job, null, emptyList()) }
        }

        @Synchronized
        private fun consumeWarmed(uri: Uri): Download? {
            val entry = warmed ?: return null
            if (entry.uri != uri) return null
            warmed = null
            return if (entry.expiresAt > SystemClock.elapsedRealtime()) entry else {
                entry.call.cancel()
                null
            }
        }

        private fun streamDownload(job: Download, source: DataSource?, listeners: List<TransferListener>) {
            if (job.call.isCanceled()) {
                job.segment.complete(false)
                return
            }
            val spec = DataSpec(job.uri)
            if (source != null) listeners.forEach { it.onTransferInitializing(source, spec, true) }
            val limit = 8 * 1024 * 1024
            var success = false
            try {
                job.call.execute().use { response ->
                    val body = response.body ?: return
                    if (response.code != 200 || body.contentLength() > limit) return
                    job.segment.markReady(Uri.parse(response.request.url.toString()), response.headers.toMultimap(), body.contentLength())
                    if (source != null) listeners.forEach { it.onTransferStart(source, spec, true) }
                    try {
                        val input = body.byteStream()
                        val buffer = ByteArray(16 * 1024)
                        var total = 0
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            if (total + count > limit || job.call.isCanceled()) return
                            total += count
                            job.segment.append(buffer, count)
                            if (source != null) listeners.forEach { it.onBytesTransferred(source, spec, true, count) }
                        }
                        if (total > 0 && !job.call.isCanceled()) success = true
                    } finally {
                        if (source != null) listeners.forEach { it.onTransferEnd(source, spec, true) }
                    }
                }
            } catch (_: IOException) {
            } finally {
                job.segment.complete(success)
            }
        }
    }

    private val parsers = DefaultHlsPlaylistParserFactory()
    private val executor = Executors.newFixedThreadPool(3)
    private val inFlight = AtomicInteger()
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
            alternate.none { it.url != null } || multivariantPlaylist.variants.any { it.url == uri }
        }

    private fun observe(parser: ParsingLoadable.Parser<HlsPlaylist>, main: (Uri) -> Boolean) =
        ParsingLoadable.Parser<HlsPlaylist> { uri, input ->
            parser.parse(uri, input).also { if (it is HlsMediaPlaylist && main(uri)) remember(it) }
        }

    @Synchronized
    private fun remember(playlist: HlsMediaPlaylist) {
        if (closed || !playlist.hasEndTag) return
        val segments = playlist.segments.map { segment ->
            UriUtil.resolveToUri(playlist.baseUri, segment.url).takeIf { uri ->
                segment.byteRangeLength == C.LENGTH_UNSET.toLong() &&
                    segment.initializationSegment == null && segment.drmInitData == null &&
                    !segment.hasGapTag && (uri.scheme == "https" || uri.scheme == "http")
            }
        }
        for ((index, uri) in segments.withIndex()) {
            if (uri == null) continue
            val next = segments.getOrNull(index + 1)?.takeUnless { it == uri }
            successors[uri] = if (uri !in successors || successors[uri] == next) next else null
        }
    }

    @Synchronized
    fun cancelPending() {
        for (job in pending.values) job.call.cancel()
        pending.clear()
    }

    @Synchronized
    fun close() {
        closed = true
        cancelPending()
        consuming?.call?.cancel()
        successors.clear()
        executor.shutdown()
    }

    @Synchronized
    private fun take(spec: DataSpec, source: DataSource, listeners: List<TransferListener>): Download? {
        if (closed || spec.uri !in successors || spec.position != 0L || spec.length != C.LENGTH_UNSET.toLong() ||
            spec.httpMethod != DataSpec.HTTP_METHOD_GET || spec.httpRequestHeaders.isNotEmpty()) return null
        val current = pending.remove(spec.uri) ?: run {
            cancelPending()
            consumeWarmed(spec.uri)
        }
        consuming = current
        val first = successors[spec.uri]
        val second = first?.let { successors[it] }
        val limit = if (current == null) 2 else 3
        for (next in listOfNotNull(first, second).distinct()) {
            if (next == spec.uri || next in pending || pending.size >= 2 || inFlight.get() >= limit) continue
            val url = next.toString().toHttpUrlOrNull() ?: continue
            val request = Request.Builder().url(url).header("User-Agent", USER_AGENT).build()
            val job = Download(next, prefetchClient.newCall(request), StreamingSegment(next), SystemClock.elapsedRealtime() + 10_000)
            pending[next] = job
            inFlight.incrementAndGet()
            executor.execute {
                try {
                    streamDownload(job, source, listeners)
                } finally {
                    inFlight.decrementAndGet()
                }
            }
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
            if (closed) throw InterruptedIOException()
            val job = take(dataSpec, this, listeners.toList())
            if (job != null) {
                val ready = try {
                    job.segment.awaitHeaders(4_000)
                } catch (error: InterruptedException) {
                    job.call.cancel()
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
                    opened = true
                    return ready.contentLength
                }
                job.call.cancel()
                finish(job)
            }
            opened = false
            return direct.open(dataSpec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val active = streaming ?: return direct.read(buffer, offset, length)
            if (length == 0) return 0
            return active.readSequential(cursor, buffer, offset, length) { closed }
        }

        override fun getUri() = prefetchedUri ?: direct.uri
        override fun getResponseHeaders() = prefetchedHeaders ?: direct.responseHeaders
        override fun close() {
            val job = currentJob
            if (job != null && streaming?.isComplete() == false) job.call.cancel()
            job?.let(::finish)
            currentJob = null
            try {
                if (!opened) direct.close()
            } finally {
                opened = false
                streaming = null
                prefetchedUri = null
                prefetchedHeaders = null
            }
        }
    }
}
