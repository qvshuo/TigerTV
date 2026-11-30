package art.anjing.tigertv.ui.player

import art.anjing.tigertv.core.productDefaults

import android.net.Uri
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import art.anjing.tigertv.core.MediaTimeline
import art.anjing.tigertv.core.HlsFilterResult
import art.anjing.tigertv.core.USER_AGENT
import art.anjing.tigertv.core.filterSmartHlsAds
import art.anjing.tigertv.core.hlsVideoVariants
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

internal fun mayFilterHls(uri: Uri): Boolean = uri.path?.endsWith(".m3u8", ignoreCase = true) == true

internal data class CachedHlsPlaylist(
    val uri: Uri,
    val bytes: ByteArray,
    val isMaster: Boolean,
    val videoVariants: Map<Uri, Boolean>,
    val timeline: MediaTimeline?,
    val firstSegmentUri: Uri?,
    val expiresAt: Long,
)

@OptIn(UnstableApi::class)
internal object HlsPlaylistCache {
    private val client = PlaybackHttp.client.newBuilder().callTimeout(8, TimeUnit.SECONDS).build()
    private val entries = LinkedHashMap<Pair<Uri, Boolean>, CachedHlsPlaylist>()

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
        if (entries.size > 4) entries.remove(entries.keys.first())
    }

    private fun firstWholeSegment(text: String, base: Uri): Uri? {
        var skipNext = false
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#")) {
                if (line.startsWith("#EXT-X-BYTERANGE:")) skipNext = true
                continue
            }
            if (skipNext) { skipNext = false; continue }
            val resolved = androidx.media3.common.util.UriUtil.resolveToUri(base.toString(), line)
            return if (resolved.scheme == "http" || resolved.scheme == "https") resolved else null
        }
        return null
    }

    fun prefetch(uri: Uri, filterAds: Boolean): CachedHlsPlaylist? {
        get(uri, filterAds)?.let { return it }
        val url = uri.toString().toHttpUrlOrNull() ?: return null
        return runCatching {
            val request = Request.Builder().url(url).header("User-Agent", USER_AGENT).build()
            client.newCall(request).execute().use { response ->
                val body = response.body ?: return null
                if (!response.isSuccessful) return null
                val limit = 10 * 1024 * 1024
                if (body.contentLength() > limit) return null
                val buffer = ByteArray(8192)
                val out = ByteArrayOutputStream()
                body.byteStream().use { input ->
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (out.size() + count > limit) return null
                        out.write(buffer, 0, count)
                    }
                }
                val original = out.toByteArray()
                val text = original.toString(Charsets.UTF_8)
                val resolved = Uri.parse(response.request.url.toString())
                val isMaster = text.lineSequence().any { it.startsWith("#EXT-X-STREAM-INF:") }
                val variants = if (isMaster) hlsVideoVariants(text, resolved.toString()).mapKeys { Uri.parse(it.key) } else emptyMap()
                val filtered = if (isMaster || !filterAds) null else runCatching { filterSmartHlsAds(text, resolved.toString()) }.getOrNull()
                val finalText = filtered?.playlist ?: text
                val entry = CachedHlsPlaylist(
                    uri = resolved,
                    bytes = filtered?.playlist?.toByteArray(Charsets.UTF_8) ?: original,
                    isMaster = isMaster,
                    videoVariants = variants,
                    timeline = filtered?.timeline,
                    firstSegmentUri = if (isMaster) null else firstWholeSegment(finalText, resolved),
                    expiresAt = SystemClock.elapsedRealtime() + 120_000,
                )
                put(uri, filterAds, entry)
                entry
            }
        }.getOrNull()
    }
}

@OptIn(UnstableApi::class)
internal class HlsPlaybackSession(val uri: Uri, val filterAds: Boolean = productDefaults.filterAds) {
    @Volatile var timeline: MediaTimeline? = null
        private set
    @Volatile var videoVariants: Map<Uri, Boolean> = emptyMap()
        private set
    private val variantTimelines = mutableMapOf<Uri, MediaTimeline>()
    private var activeVariant: Uri? = null

    @Synchronized
    fun registerVideoVariants(variants: Map<Uri, Boolean>) {
        variantTimelines.clear()
        videoVariants = variants
        activeVariant = null
        timeline = null
    }

    @Synchronized
    fun updateTimeline(playlist: Uri, value: MediaTimeline?) {
        if (playlist in videoVariants) {
            if (value == null) variantTimelines.remove(playlist) else variantTimelines[playlist] = value
            if (activeVariant == null) activeVariant = playlist
        }
        if (playlist == uri || playlist == activeVariant) timeline = value
    }

    @Synchronized
    fun selectVideoVariant(playlist: Uri) {
        if (playlist !in videoVariants) return
        activeVariant = playlist
        timeline = variantTimelines[playlist]
    }

    fun selectVideoVariant(master: HlsMultivariantPlaylist, primary: Uri, format: Format) {
        val groupFormat = format.buildUpon().setId(null).setMetadata(null).build()
        val candidates = master.variants.filter {
            it.url in videoVariants && it.format.buildUpon().setId(null).setMetadata(null).build() == groupFormat
        }
        val variant = candidates.singleOrNull() ?: candidates.firstOrNull { it.url == primary }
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
        val variant = current?.videoVariants?.get(dataSpec.uri)
        val fullRequest = dataSpec.position == 0L && dataSpec.length == C.LENGTH_UNSET.toLong()
        delegated = current == null || !current.filterAds || !mayFilterHls(current.uri) ||
            (dataSpec.uri != current.uri && variant != true) || !fullRequest
        if (delegated) {
            val length = upstream.open(dataSpec)
            if (variant == false && fullRequest) current.updateTimeline(dataSpec.uri, null)
            return length
        }
        val playback = checkNotNull(current)
        if (filter == null) {
            HlsPlaylistCache.get(dataSpec.uri, playback.filterAds)?.let { hit ->
                resolved = hit.uri
                if (hit.isMaster && dataSpec.uri == playback.uri) playback.registerVideoVariants(hit.videoVariants)
                else if (!hit.isMaster) playback.updateTimeline(dataSpec.uri, hit.timeline)
                bytes = hit.bytes
                position = 0
                return hit.bytes.size.toLong()
            }
        }
        upstream.open(dataSpec)
        resolved = upstream.uri ?: dataSpec.uri
        val collected = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var tooLarge = false
        try {
            while (true) {
                val count = upstream.read(buffer, 0, buffer.size)
                if (count == C.RESULT_END_OF_INPUT) break
                if (collected.size() + count > 10 * 1024 * 1024) { tooLarge = true; break }
                collected.write(buffer, 0, count)
            }
        } finally { upstream.close() }
        if (tooLarge) {
            playback.updateTimeline(dataSpec.uri, null)
            delegated = true
            return upstream.open(dataSpec)
        }
        val filterStart = android.os.SystemClock.elapsedRealtimeNanos()
        val original = collected.toByteArray()
        val text = original.toString(Charsets.UTF_8)
        val master = text.lineSequence().any { it.startsWith("#EXT-X-STREAM-INF:") }
        if (master && dataSpec.uri == playback.uri) {
            playback.registerVideoVariants(hlsVideoVariants(text, resolved.toString()).mapKeys { Uri.parse(it.key) })
        }
        val filtered = try {
            if (master) null else if (filter != null) filter(text)
            else filterSmartHlsAds(text, resolved.toString())
        } catch (_: IllegalArgumentException) { null }
        android.util.Log.d("TigerTVHls", "matched=${filtered != null} filterMs=${(android.os.SystemClock.elapsedRealtimeNanos() - filterStart) / 1_000_000.0}")
        if (!master) playback.updateTimeline(dataSpec.uri, filtered?.timeline)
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
