package art.anjing.tigertv.core

import art.anjing.tigertv.shared.hlsHeuristicsJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

@Serializable
internal data class HlsHeuristics(
    val audioCodecs: Set<String>,
    val playlistTtlMs: Long,
    val prefetchTimeoutMs: Long,
    val segmentPrefetchTimeoutMs: Long,
    val warmSegmentTtlMs: Long,
    val maxSegmentBytes: Int,
    val playlistCacheEntries: Int,
    val maxPendingPrefetchBytes: Int,
    val nextPreheatRemainingSeconds: Int,
    val nextPreheatEndMarginSeconds: Int,
    val nextPreheatAheadSeconds: Int,
    val common: CommonAdRules,
    val strategies: List<AdStrategy>,
)

@Serializable
internal data class CommonAdRules(val minSeconds: Double, val maxSeconds: Double)

@Serializable
internal data class AdStrategy(
    val id: String, val segmentPath: String, val durationsMicros: List<List<Long>> = emptyList(),
    val durationWindowsMicros: List<List<Long>> = emptyList(),
    val repeated: Boolean = false, val allowEnd: Boolean = false, val contentPath: String? = null,
    val requireAllDurations: Boolean = false, val innerDiscontinuityOffsets: Set<Int> = emptySet(),
) {
    @Transient val segmentPattern = Regex(segmentPath)
    @Transient val contentPattern = contentPath?.let(::Regex)

    fun contentSide(path: String): Boolean = contentPattern?.matches(path) ?: !segmentPattern.matches(path)
}

data class HlsPrefetchDefaults(
    val playlistTtlMs: Long,
    val prefetchTimeoutMs: Long,
    val segmentPrefetchTimeoutMs: Long,
    val warmSegmentTtlMs: Long,
    val maxSegmentBytes: Int,
    val playlistCacheEntries: Int,
    val maxPendingPrefetchBytes: Int,
    val nextPreheatRemainingSeconds: Int,
    val nextPreheatEndMarginSeconds: Int,
    val nextPreheatAheadSeconds: Int,
)

val hlsPrefetchDefaults: HlsPrefetchDefaults by lazy {
    hlsHeuristics.let {
        HlsPrefetchDefaults(
            it.playlistTtlMs,
            it.prefetchTimeoutMs,
            it.segmentPrefetchTimeoutMs,
            it.warmSegmentTtlMs,
            it.maxSegmentBytes,
            it.playlistCacheEntries,
            it.maxPendingPrefetchBytes,
            it.nextPreheatRemainingSeconds,
            it.nextPreheatEndMarginSeconds,
            it.nextPreheatAheadSeconds,
        )
    }
}

internal val hlsHeuristics by lazy { wireJson.decodeFromString<HlsHeuristics>(hlsHeuristicsJson) }
private val uriAuthority = Regex("^(?:[A-Za-z][A-Za-z0-9+.-]*:)?//[^/]*")
private fun uriPath(uri: String) = uri.substringBefore('?').substringBefore('#').replaceFirst(uriAuthority, "")

internal fun normalizePathSegments(rawPath: String, keepTrailingSlash: Boolean = false): String {
    if (!keepTrailingSlash && '.' !in rawPath && !rawPath.contains("%2e", ignoreCase = true)) return rawPath
    val parts = rawPath.split('/')
    val resolved = mutableListOf<String>()
    for ((index, part) in parts.withIndex()) {
        when (part.lowercase().replace("%2e", ".")) {
            "." -> if (keepTrailingSlash && index == parts.lastIndex) resolved.add("")
            ".." -> {
                if (resolved.size > 1) resolved.removeAt(resolved.lastIndex)
                if (keepTrailingSlash && index == parts.lastIndex) resolved.add("")
            }
            else -> resolved.add(part)
        }
    }
    return resolved.joinToString("/")
}

private fun segmentPath(uri: String, baseDirectory: String): String {
    val path = uriPath(uri)
    val absolute = if (path.startsWith('/')) path else baseDirectory + path
    val normalized = normalizePathSegments(absolute)
    return if (normalized.startsWith('/')) normalized else "/$normalized"
}

fun filterSmartHlsAds(playlist: String, playlistUrl: String = ""): HlsFilterResult? {
    if ("#EXT-X-DISCONTINUITY" !in playlist) return null
    val vod = parseHlsVod(playlist) ?: return null
    return rewriteHlsVod(vod, smartAdIndices(vod, playlistUrl))
}

private fun smartAdIndices(vod: HlsVod, playlistUrl: String): Set<Int> {
    val params = hlsHeuristics
    val segments = vod.segments
    val accepted = mutableSetOf<Int>()
    fun propose(start: Int, end: Int) {
        if (start >= end || (start until end).any { it in accepted }) return
        val seconds = segments.subList(start, end).sumOf { it.micros } / 1_000_000.0
        if (!isAdDuration(seconds)) return
        accepted.addAll(start until end)
    }

    val boundaries = segments.indices.filter { it == 0 || segments[it].discontinuity } + segments.size
    if (boundaries.size < 3) return accepted
    val dir = uriPath(playlistUrl).substringBeforeLast('/', "")
    val baseDirectory = if (dir.isEmpty()) "/" else if (dir.startsWith('/')) "$dir/" else "/$dir/"
    val paths = arrayOfNulls<String>(segments.size)
    fun path(index: Int): String = paths[index]
        ?: segmentPath(segments[index].uri, baseDirectory).also { paths[index] = it }

    for (strategy in params.strategies) {
        val step = if (strategy.innerDiscontinuityOffsets.isEmpty()) 1 else 2
        val candidates = buildList {
            val first = if (strategy.repeated) 0 else 1
            for (index in first until boundaries.size - step) {
                val start = boundaries[index]
                val end = boundaries[index + step]
                val count = end - start
                if (end == segments.size && !strategy.allowEnd || step == 2 &&
                    boundaries[index + 1] - start !in strategy.innerDiscontinuityOffsets) continue
                val matchingDurations = strategy.durationsMicros.any { durations ->
                    durations.size == count && durations.indices.all { segments[start + it].micros == durations[it] }
                }
                val windows = strategy.durationWindowsMicros
                if (!matchingDurations && (windows.size != count || windows.indices.any {
                    val (min, max) = windows[it]
                    segments[start + it].micros !in min..max
                })) continue
                if (start > 0 && !strategy.contentSide(path(start - 1))) continue
                if (end < segments.size && !strategy.contentSide(path(end))) continue
                if ((start until end).all { !segments[it].encrypted && strategy.segmentPattern.matches(path(it)) }) {
                    add(start to end)
                }
            }
        }
        if (strategy.requireAllDurations) {
            val found = candidates.map { (start, end) -> segments.subList(start, end).map { it.micros } }.toSet()
            if (!found.containsAll(strategy.durationsMicros)) continue
        }
        val matching = if (strategy.repeated) {
            candidates.groupBy { (start, end) -> (start until end).map { path(it) to segments[it].byteRange } }.values
                .filter { it.size > 1 }.flatten()
        } else candidates
        for ((start, end) in matching) propose(start, end)
    }

    return accepted
}

private fun isAdDuration(seconds: Double): Boolean = hlsHeuristics.common.run { seconds in minSeconds..maxSeconds }
