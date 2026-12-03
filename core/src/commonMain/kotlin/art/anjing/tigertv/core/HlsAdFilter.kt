package art.anjing.tigertv.core

import kotlin.math.roundToLong

data class HlsFilterResult(val playlist: String, val removed: List<MediaInterval>)

internal data class HlsSegment(
    val uri: String, val extinf: String, val micros: Long,
    val discontinuity: Boolean, val key: String?, val implicitIv: Boolean,
    val tags: List<String>, val map: HlsMap?, val byteRange: HlsByteRange?,
) {
    val encrypted: Boolean get() = key != null && key != "#EXT-X-KEY:METHOD=NONE"
}

internal data class HlsMap(val tag: String, val key: String?)
internal data class HlsByteRange(val length: Long, val offset: Long) {
    val end: Long get() = offset + length
}

private val rangePattern = Regex("([0-9]+)(?:@([0-9]+))?")
private const val MAX_SAFE_INTEGER = 9_007_199_254_740_991L
private fun byteRange(raw: String, previousEnd: Long? = null): HlsByteRange? {
    val parts = rangePattern.matchEntire(raw)?.groupValues ?: return null
    val length = parts[1].toLongOrNull()?.takeIf { it > 0 } ?: return null
    val offset = if (parts[2].isEmpty()) previousEnd ?: return null else parts[2].toLongOrNull() ?: return null
    if (offset > MAX_SAFE_INTEGER - length) return null
    return HlsByteRange(length, offset)
}

internal data class HlsVod(
    val headers: List<String>, val segments: List<HlsSegment>, val trailingDiscontinuity: Boolean, val sequence: Long,
)

private fun isDigits(s: String, start: Int = 0): Boolean {
    if (start >= s.length) return false
    for (i in start until s.length) if (s[i] !in '0'..'9') return false
    return true
}

private fun isHexLower(s: String): Boolean {
    if (s.isEmpty()) return false
    for (i in 0 until s.length) {
        val c = s[i]
        if (c !in '0'..'9' && c !in 'a'..'f') return false
    }
    return true
}

private fun isExplicitIv(s: String): Boolean {
    if (s.length != 34 || s[0] != '0' || (s[1] != 'x' && s[1] != 'X')) return false
    for (i in 2 until 34) {
        val c = s[i]
        if (c !in '0'..'9' && c !in 'a'..'f' && c !in 'A'..'F') return false
    }
    return true
}

private fun isVodHeader(line: String): Boolean = when {
    line == "#EXT-X-PLAYLIST-TYPE:VOD" -> true
    line.startsWith("#EXT-X-VERSION:") -> isDigits(line, 15)
    line.startsWith("#EXT-X-TARGETDURATION:") -> isDigits(line, 22)
    line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> isDigits(line, 22)
    else -> false
}

private fun quoted(value: String) = value.length > 2 && value.first() == '"' && value.last() == '"'

private fun parseHlsAttributes(raw: String): Map<String, String>? {
    if (raw.isEmpty()) return null
    val result = LinkedHashMap<String, String>(4)
    var i = 0
    val n = raw.length
    while (i < n) {
        val keyStart = i
        while (i < n && (raw[i] in 'A'..'Z' || raw[i] == '-')) i++
        if (i == keyStart || i >= n || raw[i] != '=') return null
        val key = raw.substring(keyStart, i)
        i++
        if (i >= n) return null
        val valStart = i
        if (raw[i] == '"') {
            val close = raw.indexOf('"', i + 1)
            if (close < 0) return null
            i = close + 1
        } else {
            val comma = raw.indexOf(',', i)
            i = if (comma < 0) n else comma
            if (i == valStart) return null
        }
        val value = raw.substring(valStart, i)
        if (result.put(key, value) != null) return null
        if (i < n) {
            if (raw[i] != ',') return null
            i++
            if (i == n) return null
        }
    }
    return result
}

/** A single complete media timeline. Unsupported segment state stays with the upstream playlist. */
internal fun parseHlsVod(playlist: String): HlsVod? {
    val lines = ArrayList<String>(256)
    var pos = 0
    val n = playlist.length
    while (pos < n) {
        var end = playlist.indexOf('\n', pos)
        val next = if (end < 0) {
            end = n
            n
        } else {
            end + 1
        }
        if (end > pos && playlist[end - 1] == '\r') end--
        if (end > pos) lines.add(playlist.substring(pos, end))
        pos = next
    }
    if (lines.firstOrNull() != "#EXTM3U" || lines.lastOrNull() != "#EXT-X-ENDLIST") return null
    val end = lines.indexOf("#EXT-X-ENDLIST")
    // Some responses append a partial URI and an exact copy of the final discontinuity and segment.
    if (end != lines.lastIndex && (end < 4 || lines.size != end + 6 ||
            !isHexLower(lines[end + 1]) || lines[end - 3] != "#EXT-X-DISCONTINUITY" ||
            lines.subList(end - 3, end) != lines.subList(end + 2, lines.lastIndex))) return null
    val headers = mutableListOf("#EXTM3U")
    val segments = ArrayList<HlsSegment>(maxOf(16, end / 2))
    val tags = mutableListOf<String>()
    var key: String? = null
    var implicitIv = false
    var map: HlsMap? = null
    var range: String? = null
    var discontinuity = false
    var extinf: String? = null
    var micros = 0L
    var total = 0L
    var sequence: Long? = null
    for (i in 1 until end) {
        val line = lines[i]
        when {
            line.startsWith("#EXT-X-KEY:") -> {
                if (extinf != null) return null
                val values = parseHlsAttributes(line.substring(11)) ?: return null
                val iv = values["IV"]
                val valid = when (values["METHOD"]) {
                    "NONE" -> values.size == 1 && "METHOD" in values
                    "AES-128" -> values.keys.all { it == "METHOD" || it == "URI" || it == "IV" || it == "KEYFORMAT" } &&
                        values["URI"]?.let { it.startsWith('"') && it.endsWith('"') && it.length > 2 } == true &&
                        (values["KEYFORMAT"] == null || values["KEYFORMAT"] == "\"identity\"") &&
                        (iv == null || isExplicitIv(iv))
                    else -> false
                }
                if (!valid) return null
                key = line
                implicitIv = values["METHOD"] == "AES-128" && iv == null
            }
            line.startsWith("#EXT-X-MAP:") -> {
                if (extinf != null || implicitIv) return null
                val attrs = parseHlsAttributes(line.substring(11)) ?: return null
                if (attrs.keys.any { it != "URI" && it != "BYTERANGE" }) return null
                val uri = attrs["URI"] ?: return null
                if (!quoted(uri) || uri.substring(1, uri.lastIndex).any(Char::isWhitespace)) return null
                val mapRange = attrs["BYTERANGE"]
                if (mapRange != null && (!quoted(mapRange) || byteRange(mapRange.substring(1, mapRange.lastIndex)) == null)) return null
                map = HlsMap(line, key)
            }
            line.startsWith("#EXT-X-BYTERANGE:") -> {
                if (range != null) return null
                range = line.substring(17)
            }
            line == "#EXT-X-DISCONTINUITY" -> {
                if (discontinuity || extinf != null) return null
                discontinuity = true
            }
            line.startsWith("#EXTINF:") -> {
                if (extinf != null) return null
                val comma = line.indexOf(',', 8)
                if (comma <= 8) return null
                val seconds = line.substring(8, comma).toDoubleOrNull() ?: return null
                if (!seconds.isFinite() || seconds <= 0 || seconds > 86400) return null
                micros = (seconds * 1_000_000).roundToLong()
                if (micros <= 0 || kotlin.math.abs(seconds * 1_000_000 - micros) > 0.000001 || total > Long.MAX_VALUE - micros - 500) return null
                total += micros
                extinf = line
            }
            line.startsWith("#EXT-X-PROGRAM-DATE-TIME:") || line.startsWith("#EXT-X-CUE-OUT:") || line == "#EXT-X-CUE-IN" -> {
                if (extinf != null) return null
                tags.add(line)
            }
            line.startsWith('#') && !line.startsWith("#EXT") -> Unit
            !line.startsWith('#') -> {
                val duration = extinf ?: return null
                if (line.any { it.isWhitespace() }) return null
                val previous = segments.lastOrNull()
                val segmentRange = range?.let { byteRange(it, previous?.takeIf { it.uri == line }?.byteRange?.end) ?: return null }
                segments.add(
                    HlsSegment(
                        line, duration, micros, discontinuity, key, implicitIv,
                        if (tags.isEmpty()) emptyList() else tags.toList(), map, segmentRange,
                    ),
                )
                range = null
                extinf = null
                discontinuity = false
                if (tags.isNotEmpty()) tags.clear()
            }
            segments.isEmpty() && extinf == null && isVodHeader(line) -> {
                if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                    if (sequence != null) return null
                    sequence = line.substring(22).toLongOrNull() ?: return null
                }
                headers.add(line)
            }
            else -> return null
        }
    }
    if (extinf != null || range != null || tags.isNotEmpty() || segments.isEmpty()) return null
    val resolvedSequence = sequence ?: 0L
    if (resolvedSequence > MAX_SAFE_INTEGER - segments.size) return null
    return HlsVod(headers, segments, discontinuity, resolvedSequence)
}

fun filterHlsAds(playlist: String, matches: (String) -> Boolean): HlsFilterResult? =
    parseHlsVod(playlist)?.let { filterHlsVod(it, matches) }

internal fun filterHlsVod(vod: HlsVod, matches: (String) -> Boolean): HlsFilterResult? =
    rewriteHlsVod(vod, vod.segments.indices.filterTo(mutableSetOf()) { matches(vod.segments[it].uri) })

internal fun rewriteHlsVod(vod: HlsVod, dropped: Set<Int>): HlsFilterResult? {
    if (dropped.isEmpty() || dropped.size == vod.segments.size) return null
    val body = StringBuilder(vod.segments.size * 48)
    val removed = mutableListOf<MediaInterval>()
    var total = 0L
    var pendingDiscontinuity = false
    var outputKey: String? = null
    var outputMap: HlsMap? = null
    fun emitKey(key: String?) {
        if (key == outputKey) return
        body.append(key ?: "#EXT-X-KEY:METHOD=NONE").append('\n')
        outputKey = key
    }
    var kept = false
    var synthesizedIv = false
    for (index in 0 until vod.segments.size) {
        val segment = vod.segments[index]
        pendingDiscontinuity = pendingDiscontinuity || segment.discontinuity
        val start = (total + 500) / 1000
        total += segment.micros
        val end = (total + 500) / 1000
        if (end <= start) return null
        if (index in dropped) {
            removed.add(MediaInterval(start, end))
            pendingDiscontinuity = true
            continue
        }
        if (pendingDiscontinuity && kept) body.append("#EXT-X-DISCONTINUITY\n")
        val key = if (segment.implicitIv && removed.isNotEmpty()) {
            synthesizedIv = true
            segment.key + ",IV=0x" + (vod.sequence + index).toString(16).padStart(32, '0')
        } else segment.key
        val map = segment.map
        if (map != null && map != outputMap) {
            emitKey(map.key)
            body.append(map.tag).append('\n')
            outputMap = map
        }
        emitKey(key)
        if (segment.tags.isNotEmpty()) {
            val prevDropped = index - 1 in dropped
            for (tag in segment.tags) {
                if (!(tag == "#EXT-X-CUE-IN" && prevDropped)) body.append(tag).append('\n')
            }
        }
        body.append(segment.extinf).append('\n')
        segment.byteRange?.let { body.append("#EXT-X-BYTERANGE:").append(it.length).append('@').append(it.offset).append('\n') }
        body.append(segment.uri).append('\n')
        kept = true
        pendingDiscontinuity = false
    }
    val headers = if (synthesizedIv) {
        vod.headers.toMutableList().also { list ->
            val version = list.indexOfFirst { it.startsWith("#EXT-X-VERSION:") }
            if (version < 0) list.add(1, "#EXT-X-VERSION:2")
            else if ((list[version].substringAfter(':').toIntOrNull() ?: 2) < 2) list[version] = "#EXT-X-VERSION:2"
        }
    } else vod.headers
    if (vod.trailingDiscontinuity) body.append("#EXT-X-DISCONTINUITY\n")
    body.append("#EXT-X-ENDLIST\n")
    val playlist = buildString(body.length + headers.size * 32) {
        for (header in headers) append(header).append('\n')
        append(body)
    }
    return HlsFilterResult(playlist, mergeMediaIntervals(removed))
}
