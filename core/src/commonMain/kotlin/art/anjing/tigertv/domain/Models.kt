package art.anjing.tigertv.domain

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

@Serializable
data class SearchResponse(
    @SerialName("query") val keyword: String,
    val works: List<VideoWork>,
    @Transient val failedSites: Int = 0,
)

@Serializable
data class SearchResult(
    val site: String,
    @SerialName("vod_id") val vodId: Int,
    @SerialName("vod_name") val vodName: String,
    @SerialName("vod_time") val vodTime: String = "",
    @SerialName("vod_remarks") val vodRemarks: String = "",
    @SerialName("vod_pic") val vodPic: String = "",
    @SerialName("vod_year") val vodYear: String = "",
    @SerialName("type_name") val typeName: String = "",
    @SerialName("site_key") val siteKey: String? = null,
    @SerialName("ambiguous_site_name") val ambiguousSiteName: Boolean = false,
) {
    @Transient val siteId: String = siteKey ?: site
    val resourceId: ResourceId get() = ResourceId(siteId, vodId)
    @Transient val coverKey: String = "${siteKey?.let { "site:$it" } ?: site}-$vodId"
}

data class ResourceId(val site: String, val vodId: Int)

fun displaySourceName(site: String): String = site.replace("🎬", "").trim()
fun isCatalogSource(name: String): Boolean = "🎬" in name && "🔞" !in name

@Serializable
data class FetchResponse(
    @SerialName("vod_id") val vodId: Int,
    val site: String,
    @SerialName("vod_name") val vodName: String = "",
    @SerialName("vod_pic") val vodPic: String = "",
    @SerialName("vod_year") val vodYear: String = "",
    @SerialName("type_name") val typeName: String = "",
    @SerialName("vod_remarks") val vodRemarks: String = "",
    @SerialName("vod_content") val vodContent: String = "",
    @SerialName("vod_actor") val vodActor: String = "",
    @SerialName("vod_director") val vodDirector: String = "",
    @SerialName("vod_area") val vodArea: String = "",
    @SerialName("vod_lang") val vodLang: String = "",
    @SerialName("play_sources") val playSources: List<PlaybackSource>,
    @SerialName("download_sources") val downloadSources: List<PlaybackSource>
)

@Serializable
data class EpisodeLink(
    val name: String,
    val url: String
)

@Serializable
data class SourceConfig(
    @SerialName("api_site") val apiSite: Map<String, SourceSite> = emptyMap()
)

@Serializable
data class SourceSite(
    val name: String,
    val api: String,
    val recommendation: SourceRecommendation? = null,
    @Transient val key: String? = null,
    @Transient val ambiguousName: Boolean = false,
) {
    val id: String get() = key ?: name
}

@Serializable
enum class SourceRecommendation(val code: String) {
    @SerialName("ad_filter_verified")
    AD_FILTER_VERIFIED("ad_filter_verified"),
    @SerialName("no_gambling_in_samples")
    NO_GAMBLING_IN_SAMPLES("no_gambling_in_samples"),
}

@Serializable
data class VideoWork(
    val id: String, val title: String, val sources: List<SearchResult>,
    @SerialName("display_source") val displaySourceId: String,
) {
    val displaySource: SearchResult get() = sources.firstOrNull { it.coverKey == displaySourceId } ?: sources.first()
    val orderedSources: List<SearchResult>
        get() {
            val first = displaySource
            return listOf(first) + sources.filter { it.coverKey != first.coverKey }
        }
}

internal fun mergeSearchWorks(
    previous: List<VideoWork>,
    fresh: List<VideoWork>,
    sourceOrder: Map<String, Int> = emptyMap(),
    keepSource: (SearchResult) -> Boolean = { false },
): List<VideoWork> {
    if (previous.isEmpty()) return fresh
    val byId = fresh.associateByTo(linkedMapOf()) { it.id }
    val freshIds = fresh.flatMapTo(mutableSetOf()) { work -> work.sources.map { it.resourceId } }
    val kept = previous.mapNotNull { old ->
        val current = byId.remove(old.id)
        val retained = old.sources.filter { keepSource(it) && it.resourceId !in freshIds }
        if (retained.isEmpty()) return@mapNotNull current
        val sources = (current?.sources.orEmpty() + retained).sortedBy { sourceOrder.getValue(it.siteId) }
        val display = current?.displaySource ?: sources.firstOrNull { it.coverKey == old.displaySourceId } ?: sources.first()
        VideoWork(old.id, display.vodName, sources, display.coverKey)
    }
    return kept + byId.values
}

@Serializable
data class PlaybackSource(val id: String, val name: String, val episodes: List<EpisodeLink>) {
    fun bookmarkedIndex(bookmark: PlaybackBookmark?): Int? {
        if (bookmark?.line != id) return null
        val savedIndex = bookmark.index ?: return null
        if (episodes.getOrNull(savedIndex)?.name == bookmark.episode) return savedIndex
        return episodes.indices.singleOrNull { episodes[it].name == bookmark.episode }
    }

    fun resumeEpisodeIndex(bookmark: PlaybackBookmark?): Int = bookmarkedIndex(bookmark) ?: 0
}

fun preferredLineIndex(lines: List<PlaybackSource>, bookmark: PlaybackBookmark?): Int {
    val remembered = lines.indexOfFirst { it.id == bookmark?.line }
    if (remembered >= 0) return remembered
    return lines.indexOfFirst { line ->
        line.episodes.isNotEmpty() && line.episodes.all { episode ->
            val path = episode.url.substringBefore('?').substringBefore('#')
            path.endsWith(".m3u8", ignoreCase = true) || path.endsWith(".mp4", ignoreCase = true)
        }
    }.coerceAtLeast(0)
}

private val taggedAlias = Regex("[（(【](?:又名|别名|原名|英文名|aka)\\s*[:：]\\s*[^)）】]+[)）】]\\s*$", RegexOption.IGNORE_CASE)
private val taggedYear = Regex("[（(【]((?:19|20)[0-9]{2})[)）】]\\s*$")
private val yearWithUnit = Regex("((?:19|20)[0-9]{2})\\s*年?")

internal fun foldWidth(text: String): String {
    if (text.none { it == '\u3000' || it in '\uFF01'..'\uFF5E' }) return text
    return buildString(text.length) {
        for (char in text) append(when (char) {
            '\u3000' -> ' '
            in '\uFF01'..'\uFF5E' -> char - 0xFEE0
            else -> char
        })
    }
}

private fun isIdentityWhitespace(ch: Char): Boolean =
    ch.isWhitespace() || ch == '\u00A0' || ch == '\uFEFF' || ch in '\u001C'..'\u001F'

private fun appendJsonString(out: StringBuilder, value: String) {
    out.append('"')
    for (i in 0 until value.length) {
        when (val c = value[i]) {
            '"' -> out.append("\\\"")
            '\\' -> out.append("\\\\")
            '\b' -> out.append("\\b")
            '\u000C' -> out.append("\\f")
            '\n' -> out.append("\\n")
            '\r' -> out.append("\\r")
            '\t' -> out.append("\\t")
            else -> if (c < ' ') {
                out.append("\\u00")
                out.append("0123456789abcdef"[c.code shr 4])
                out.append("0123456789abcdef"[c.code and 15])
            } else out.append(c)
        }
    }
    out.append('"')
}

private fun workIdentity(title: String, year: String, coverKey: String): String {
    val normalizedTitle = buildString(title.length) {
        for (i in 0 until title.length) {
            val ch = title[i]
            if (!isIdentityWhitespace(ch)) append(ch.lowercaseChar())
        }
    }
    if (normalizedTitle.isEmpty() || year.isEmpty()) {
        return buildString(coverKey.length + 10) {
            append("[null,")
            appendJsonString(this, coverKey)
            append(']')
        }
    }
    return buildString(normalizedTitle.length + year.length + 7) {
        append('[')
        appendJsonString(this, normalizedTitle)
        append(",\"")
        append(year)
        append("\"]")
    }
}

private fun endsWithBracket(text: String): Boolean =
    text.isNotEmpty() && text[text.lastIndex].let { it == ')' || it == '）' || it == '】' }

fun workId(source: SearchResult): String {
    val title = foldWidth(source.vodName).trim(::isIdentityWhitespace)
    val withoutAlias = if (endsWithBracket(title)) taggedAlias.replace(title, "").trimEnd(::isIdentityWhitespace).ifBlank { title } else title
    val rawYear = foldWidth(source.vodYear).trim(::isIdentityWhitespace)
    val year = yearWithUnit.matchEntire(rawYear)?.groupValues?.get(1).orEmpty()
    val tagged = if (endsWithBracket(withoutAlias)) taggedYear.find(withoutAlias) else null
    if (tagged != null && (year.isEmpty() || year == tagged.groupValues[1])) {
        val main = withoutAlias.substring(0, tagged.range.first).trimEnd(::isIdentityWhitespace)
        if (main.isNotEmpty()) return workIdentity(main, tagged.groupValues[1], source.coverKey)
    }
    return workIdentity(withoutAlias, year, source.coverKey)
}

internal class WorkIndex(private val sourceOrder: Map<String, Int>) {
    private class Group(val display: SearchResult) {
        val sources = mutableListOf<SearchResult>()
        var snapshot: VideoWork? = null
    }

    private val seen = mutableSetOf<ResourceId>()
    private val groups = linkedMapOf<String, Group>()
    private var published: List<VideoWork>? = null
    val sourceCount get() = seen.size

    fun addPage(page: List<SearchResult>) {
        val hasOrder = sourceOrder.isNotEmpty()
        for (result in page) {
            if (!seen.add(result.resourceId)) continue
            val group = groups.getOrPut(workId(result)) { Group(result) }
            val list = group.sources
            if (!hasOrder || list.isEmpty()) {
                list.add(result)
            } else {
                val order = sourceOrder[result.siteId] ?: Int.MAX_VALUE
                if (order >= (sourceOrder[list[list.lastIndex].siteId] ?: Int.MAX_VALUE)) {
                    list.add(result)
                } else {
                    var lo = 0
                    var hi = list.size
                    while (lo < hi) {
                        val mid = (lo + hi) ushr 1
                        val midOrder = sourceOrder[list[mid].siteId] ?: Int.MAX_VALUE
                        if (midOrder <= order) lo = mid + 1 else hi = mid
                    }
                    list.add(lo, result)
                }
            }
            group.snapshot = null
            published = null
        }
    }

    fun snapshot(): List<VideoWork> = published ?: groups.map { (id, group) ->
        group.snapshot ?: VideoWork(id, group.display.vodName, group.sources.toList(), group.display.coverKey).also {
            group.snapshot = it
        }
    }.also { published = it }
}

@Serializable
data class PlaybackBookmark(val line: String, val episode: String, val index: Int? = null)

fun episodePositionKey(name: String, index: Int): String = "${name.length}:$name:$index"

data class RecentPlayback(
    val workId: String, val source: SearchResult, val bookmark: PlaybackBookmark,
    val positions: Map<String, Map<String, Long>>, val progressPercent: Int?, val playedAt: Long,
    val cardSource: SearchResult = source, val cardPoster: String? = null,
) {
    val positionMillis: Long get() = positions[bookmark.line]?.let { line ->
        bookmark.index?.let { line[episodePositionKey(bookmark.episode, it)] }
    } ?: 0
}

@Serializable
data class HotSearchCategory(val id: String, val name: String)

@Serializable
data class HotSearchItem(
    val id: String, val title: String, val year: String,
    val poster: String, val rating: Double?, val ratingCount: Int,
    val status: String
)
