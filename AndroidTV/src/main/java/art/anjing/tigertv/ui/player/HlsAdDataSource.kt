package art.anjing.tigertv.ui.player

import android.net.Uri
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import art.anjing.tigertv.core.HlsFilterResult
import art.anjing.tigertv.core.MediaInterval
import art.anjing.tigertv.core.USER_AGENT
import art.anjing.tigertv.core.filterSmartHlsAds
import art.anjing.tigertv.core.hlsPrefetchDefaults
import art.anjing.tigertv.core.hlsVideoVariants
import art.anjing.tigertv.core.productDefaults
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

internal fun mayFilterHls(uri: Uri): Boolean = uri.path?.endsWith(".m3u8", ignoreCase = true) == true

internal data class CachedHlsPlaylist(
    val uri: Uri,
    val bytes: ByteArray,
    val isMaster: Boolean,
    val videoVariants: Map<Uri, Boolean>,
    val removed: List<MediaInterval>,
    val firstSegmentUri: Uri?,
    val expiresAt: Long,
)

@OptIn(UnstableApi::class)
internal object HlsPlaylistCache {
    private val client = PlaybackHttp.client.newBuilder()
        .callTimeout(hlsPrefetchDefaults.prefetchTimeoutMs, TimeUnit.MILLISECONDS)
        .build()
    private val entries = LinkedHashMap<Pair<Uri, Boolean>, CachedHlsPlaylist>()
    private val inFlight = mutableMapOf<Pair<Uri, Boolean>, CompletableDeferred<CachedHlsPlaylist?>>()

    @Synchronized
    fun get(uri: Uri, filterAds: Boolean): CachedHlsPlaylist? {
        val key = uri to filterAds
        val entry = entries.remove(key) ?: return null
        if (entry.expiresAt <= SystemClock.elapsedRealtime()) return null
        entries[key] = entry
        return entry
    }

    @Synchronized
    private fun put(uri: Uri, filterAds: Boolean, value: CachedHlsPlaylist) {
        val key = uri to filterAds
        entries.remove(key)
        entries[key] = value
        if (entries.size > hlsPrefetchDefaults.playlistCacheEntries) entries.remove(entries.keys.first())
    }

    private fun firstWholeSegment(text: String, base: Uri): Uri? {
        var skipNext = false
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#")) {
                if (line.startsWith("#EXT-X-BYTERANGE:") || line == "#EXT-X-GAP") skipNext = true
                if (line.startsWith("#EXT-X-MAP:")) return null
                continue
            }
            if (skipNext) { skipNext = false; continue }
            val resolved = androidx.media3.common.util.UriUtil.resolveToUri(base.toString(), line)
            return if (resolved.scheme == "http" || resolved.scheme == "https") resolved else null
        }
        return null
    }

    suspend fun prefetch(uri: Uri, filterAds: Boolean): CachedHlsPlaylist? {
        get(uri, filterAds)?.let { return it }
        val key = uri to filterAds
        val existing: CompletableDeferred<CachedHlsPlaylist?>?
        val created: CompletableDeferred<CachedHlsPlaylist?>?
        synchronized(this) {
            entries[key]?.takeIf { it.expiresAt > SystemClock.elapsedRealtime() }?.let { return it }
            existing = inFlight[key]
            created = if (existing == null) CompletableDeferred<CachedHlsPlaylist?>().also { inFlight[key] = it } else null
        }
        if (existing != null) return existing.await()
        val deferred = created!!
        val url = uri.toString().toHttpUrlOrNull()
        if (url == null) {
            synchronized(this) { if (inFlight[key] === deferred) inFlight.remove(key) }
            deferred.complete(null)
            return null
        }
        val request = Request.Builder().url(url).header("User-Agent", USER_AGENT).build()
        return try {
            client.newCall(request).read { response ->
                val body = response.body ?: return@read null
                if (!response.isSuccessful) return@read null
                val limit = productDefaults.maxResponseBytes
                if (body.contentLength() > limit) return@read null
                val buffer = ByteArray(8192)
                val out = ByteArrayOutputStream()
                body.byteStream().use { input ->
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (out.size() + count > limit) return@read null
                        out.write(buffer, 0, count)
                    }
                }
                val original = out.toByteArray()
                val text = original.toString(Charsets.UTF_8).trimStart('\uFEFF', ' ', '\t', '\r', '\n')
                if (!text.startsWith("#EXTM3U")) return@read null
                val resolved = response.request.url.toString().toUri()
                val isMaster = text.lineSequence().any { it.startsWith("#EXT-X-STREAM-INF:") }
                if (!isMaster && text.lineSequence().none { it == "#EXT-X-ENDLIST" }) return@read null
                val variants = if (isMaster) hlsVideoVariants(text, resolved.toString()).mapKeys { it.key.toUri() } else emptyMap()
                val filtered = if (isMaster || !filterAds) null else runCatching { filterSmartHlsAds(text, resolved.toString()) }.getOrNull()
                val finalText = filtered?.playlist ?: text
                CachedHlsPlaylist(
                    uri = resolved,
                    bytes = filtered?.playlist?.toByteArray(Charsets.UTF_8) ?: original,
                    isMaster = isMaster,
                    videoVariants = variants,
                    removed = filtered?.removed.orEmpty(),
                    firstSegmentUri = if (isMaster) null else firstWholeSegment(finalText, resolved),
                    expiresAt = SystemClock.elapsedRealtime() + hlsPrefetchDefaults.playlistTtlMs,
                )
            }?.also { put(uri, filterAds, it) }.also { deferred.complete(it) }
        } catch (e: CancellationException) {
            deferred.complete(null)
            throw e
        } catch (_: Throwable) {
            deferred.complete(null)
            null
        } finally {
            synchronized(this) { if (inFlight[key] === deferred) inFlight.remove(key) }
        }
    }

    private suspend fun Call.read(parse: (Response) -> CachedHlsPlaylist?): CachedHlsPlaylist? =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { cancel() }
            enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resume(null)
                }

                override fun onResponse(call: Call, response: Response) {
                    val parsed = try {
                        response.use(parse)
                    } catch (_: Exception) {
                        null
                    }
                    if (continuation.isActive) continuation.resume(parsed)
                }
            })
        }
}

@OptIn(UnstableApi::class)
internal class HlsPlaybackSession(val uri: Uri, val filterAds: Boolean = productDefaults.filterAds) {
    @Volatile var removed: List<MediaInterval> = emptyList()
        private set
    @Volatile var videoVariants: Map<Uri, Boolean> = emptyMap()
        private set
    private val variantTimelines = mutableMapOf<Uri, List<MediaInterval>>()
    private val playlistAliases = mutableMapOf<Uri, Uri>()
    private var activeVariant: Uri? = null

    @Synchronized
    fun registerVideoVariants(variants: Map<Uri, Boolean>) {
        variantTimelines.clear()
        val masterAliases = playlistAliases.filterValues { it == uri }
        playlistAliases.clear()
        playlistAliases.putAll(masterAliases)
        videoVariants = variants
        activeVariant = null
        removed = emptyList()
    }

    @Synchronized
    fun registerAlias(requested: Uri, resolved: Uri) {
        if (requested != resolved) playlistAliases[resolved] = requested
    }

    @Synchronized
    fun isKnownVariant(requestUri: Uri): Boolean? {
        val canonical = playlistAliases[requestUri] ?: requestUri
        return videoVariants[canonical]
    }

    @Synchronized
    fun isMainOrAliased(requestUri: Uri): Boolean {
        val canonical = playlistAliases[requestUri] ?: requestUri
        return canonical == uri
    }

    @Synchronized
    fun updateRemoved(playlist: Uri, value: List<MediaInterval>) {
        val canonical = playlistAliases[playlist] ?: playlist
        if (canonical in videoVariants) {
            if (value.isEmpty()) variantTimelines.remove(canonical) else variantTimelines[canonical] = value
            if (activeVariant == null) activeVariant = canonical
        }
        if (canonical == uri || canonical == activeVariant) removed = value
    }

    @Synchronized
    fun selectVideoVariant(playlist: Uri) {
        val canonical = playlistAliases[playlist] ?: playlist
        if (canonical !in videoVariants) return
        activeVariant = canonical
        removed = variantTimelines[canonical].orEmpty()
    }

    fun selectVideoVariant(master: HlsMultivariantPlaylist, primary: Uri, format: Format) {
        val groupFormat = format.buildUpon().setId(null).setMetadata(null).build()
        val exact = master.variants.filter {
            it.url in videoVariants && it.format.buildUpon().setId(null).setMetadata(null).build() == groupFormat
        }
        val fuzzy = if (exact.isEmpty()) master.variants.filter {
            it.url in videoVariants &&
                it.format.width == format.width &&
                it.format.height == format.height &&
                (format.codecs == null || it.format.codecs == format.codecs)
        } else exact
        val candidates = fuzzy.ifEmpty { master.variants.filter { it.url == primary && it.url in videoVariants } }
        val variant = candidates.singleOrNull() ?: candidates.firstOrNull { it.url == primary } ?: candidates.firstOrNull()
        if (variant != null) selectVideoVariant(variant.url)
    }
}

@OptIn(UnstableApi::class)
internal class HlsAdDataSource(
    private val upstream: DataSource,
    private val session: HlsPlaybackSession?,
    private val filter: ((String) -> HlsFilterResult?)? = null,
) : DataSource {
    private var bytes: ByteArray? = null
    private var position = 0
    private var resolved: Uri? = null
    private var delegated = false

    override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        val current = session
        val variant = current?.isKnownVariant(dataSpec.uri)
        val fullRequest = dataSpec.position == 0L && dataSpec.length == C.LENGTH_UNSET.toLong()
        val matchingPlaylist = current != null && mayFilterHls(current.uri) && fullRequest &&
            (current.isMainOrAliased(dataSpec.uri) || variant == true)
        if (current != null && matchingPlaylist && filter == null) {
            HlsPlaylistCache.get(dataSpec.uri, current.filterAds)?.let { hit ->
                delegated = false
                resolved = hit.uri
                current.registerAlias(dataSpec.uri, hit.uri)
                if (hit.isMaster && current.isMainOrAliased(dataSpec.uri)) current.registerVideoVariants(hit.videoVariants)
                else if (!hit.isMaster && current.filterAds) current.updateRemoved(dataSpec.uri, hit.removed)
                bytes = hit.bytes
                position = 0
                return hit.bytes.size.toLong()
            }
        }
        if (current == null || !matchingPlaylist || !current.filterAds) {
            delegated = true
            val length = upstream.open(dataSpec)
            if (current != null && variant == false && fullRequest) current.updateRemoved(dataSpec.uri, emptyList())
            return length
        }
        delegated = false
        val playback = current
        val collected = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var tooLarge = false
        val finalUri: Uri
        try {
            upstream.open(dataSpec)
            finalUri = upstream.uri ?: dataSpec.uri
            resolved = finalUri
            while (true) {
                val count = upstream.read(buffer, 0, buffer.size)
                if (count == C.RESULT_END_OF_INPUT) break
                if (collected.size() + count > productDefaults.maxResponseBytes) { tooLarge = true; break }
                collected.write(buffer, 0, count)
            }
        } finally { upstream.close() }
        playback.registerAlias(dataSpec.uri, finalUri)
        if (tooLarge) {
            playback.updateRemoved(dataSpec.uri, emptyList())
            delegated = true
            return upstream.open(dataSpec)
        }
        val original = collected.toByteArray()
        val text = original.toString(Charsets.UTF_8).trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        val master = text.lineSequence().any { it.startsWith("#EXT-X-STREAM-INF:") }
        if (master && playback.isMainOrAliased(dataSpec.uri)) {
            playback.registerVideoVariants(hlsVideoVariants(text, finalUri.toString()).mapKeys { it.key.toUri() })
        }
        val filtered = try {
            if (master) null else if (filter != null) filter(text)
            else filterSmartHlsAds(text, finalUri.toString())
        } catch (_: IllegalArgumentException) { null }
        if (!master) playback.updateRemoved(dataSpec.uri, filtered?.removed.orEmpty())
        bytes = filtered?.playlist?.toByteArray(Charsets.UTF_8) ?: original
        position = 0
        return bytes!!.size.toLong()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (delegated) return upstream.read(buffer, offset, length)
        if (length == 0) return 0
        val data = bytes ?: return C.RESULT_END_OF_INPUT
        if (position >= data.size) return C.RESULT_END_OF_INPUT
        val count = minOf(length, data.size - position)
        data.copyInto(buffer, offset, position, position + count)
        position += count
        return count
    }

    override fun getUri(): Uri? = if (delegated) upstream.uri else resolved
    override fun getResponseHeaders(): Map<String, List<String>> = if (delegated) upstream.responseHeaders else emptyMap()
    override fun close() {
        if (delegated) upstream.close()
        bytes = null
        resolved = null
    }
}
