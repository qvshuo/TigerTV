package art.anjing.tigertv.ui.player

import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.UriUtil
import androidx.media3.datasource.ByteArrayDataSource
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
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

@androidx.annotation.OptIn(UnstableApi::class)
internal class HlsSegmentPrefetch(private val upstream: DataSource.Factory) : HlsPlaylistParserFactory {
    private data class Segment(val bytes: ByteArray, val uri: Uri, val headers: Map<String, List<String>>)

    private class Download(val uri: Uri, val call: Call) {
        val expiresAt = SystemClock.elapsedRealtime() + 8_000
        lateinit var result: Future<Segment?>
    }

    private companion object {
        val http = OkHttpClient.Builder().callTimeout(8, TimeUnit.SECONDS).followSslRedirects(false).build()
    }

    private val parsers = DefaultHlsPlaylistParserFactory()
    private val executor = Executors.newFixedThreadPool(2)
    private val inFlight = AtomicInteger()
    private val successors = mutableMapOf<Uri, Uri?>()
    private var pending: Download? = null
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
        pending?.call?.cancel()
        pending = null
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
        val current = pending?.takeIf { it.uri == spec.uri }
        if (current == null) cancelPending() else pending = null
        consuming = current
        val next = successors[spec.uri]
        val limit = if (current == null) 1 else 2
        if (next != null && inFlight.get() < limit) {
            val url = next.toString().toHttpUrlOrNull() ?: return current
            val request = Request.Builder().url(url).header("User-Agent", USER_AGENT).build()
            val job = Download(next, http.newCall(request))
            inFlight.incrementAndGet()
            job.result = executor.submit<Segment?> {
                try {
                    fetch(job, source, listeners)
                } finally {
                    inFlight.decrementAndGet()
                }
            }
            pending = job
        }
        return current
    }

    @Synchronized
    private fun finish(job: Download) {
        if (consuming === job) consuming = null
    }

    private fun fetch(job: Download, source: DataSource, listeners: List<TransferListener>): Segment? {
        if (job.call.isCanceled()) return null
        val spec = DataSpec(job.uri)
        listeners.forEach { it.onTransferInitializing(source, spec, true) }
        val limit = 8 * 1024 * 1024
        return try {
            job.call.execute().use { response ->
                val body = response.body ?: return null
                if (response.code != 200 || body.contentLength() > limit) return null
                listeners.forEach { it.onTransferStart(source, spec, true) }
                try {
                    val input = body.byteStream()
                    val data = ByteArrayOutputStream()
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (data.size() + count > limit) return null
                        listeners.forEach { it.onBytesTransferred(source, spec, true, count) }
                        data.write(buffer, 0, count)
                    }
                    if (data.size() == 0 || job.call.isCanceled()) return null
                    Segment(data.toByteArray(), Uri.parse(response.request.url.toString()), response.headers.toMultimap())
                } finally {
                    listeners.forEach { it.onTransferEnd(source, spec, true) }
                }
            }
        } catch (_: IOException) {
            null
        }
    }

    fun source(): DataSource = object : DataSource {
        private val direct = upstream.createDataSource()
        private val listeners = mutableListOf<TransferListener>()
        private var active = direct
        private var prefetched: Segment? = null

        override fun addTransferListener(listener: TransferListener) {
            listeners += listener
            direct.addTransferListener(listener)
        }

        override fun open(dataSpec: DataSpec): Long {
            active = direct
            prefetched = null
            if (closed) throw InterruptedIOException()
            val job = take(dataSpec, this, listeners.toList())
            if (job != null) {
                val segment = try {
                    val waitMs = (job.expiresAt - SystemClock.elapsedRealtime()).coerceIn(0, 2_000)
                    job.result.get(waitMs, TimeUnit.MILLISECONDS)
                } catch (_: TimeoutException) {
                    job.call.cancel()
                    cancelPending()
                    null
                } catch (_: ExecutionException) {
                    null
                } catch (error: InterruptedException) {
                    job.call.cancel()
                    cancelPending()
                    throw InterruptedIOException().apply { initCause(error) }
                } finally {
                    finish(job)
                }
                if (closed) throw InterruptedIOException()
                if (segment != null) {
                    prefetched = segment
                    active = ByteArrayDataSource(segment.bytes)
                }
            }
            return active.open(dataSpec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int) = active.read(buffer, offset, length)
        override fun getUri() = prefetched?.uri ?: active.uri
        override fun getResponseHeaders() = prefetched?.headers ?: active.responseHeaders
        override fun close() {
            try {
                active.close()
            } finally {
                active = direct
                prefetched = null
            }
        }
    }
}
