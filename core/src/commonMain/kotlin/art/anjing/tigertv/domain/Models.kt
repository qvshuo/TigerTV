package art.anjing.tigertv.domain

import art.anjing.tigertv.shared.catalogRulesJson
import kotlinx.serialization.json.Json
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

@Serializable
data class SearchResponse(
    @SerialName("query") val keyword: String,
    val works: List<VideoWork>,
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
    @Transient val resourceId = if (siteKey == null) ResourceId(site, vodId) else ResourceId.forSite(siteKey, vodId)
}

data class ResourceId(val site: String, val vodId: Int) {
    val key: String = "$site-$vodId"

    companion object {
        fun forSite(siteKey: String, vodId: Int) = ResourceId("site:$siteKey", vodId)
    }
}

@Serializable
private data class CatalogRules(
    val sourceMarker: String,
    val excludedMarker: String,
    val taggedAlias: String,
    val taggedYear: String,
    val yearWithUnit: String,
    val preferredMediaSuffixes: List<String>,
)

private val catalogRules = Json.decodeFromString<CatalogRules>(catalogRulesJson)

fun displaySourceName(site: String): String = site.replace(catalogRules.sourceMarker, "").trim()
fun isCatalogSource(name: String): Boolean = catalogRules.sourceMarker in name && catalogRules.excludedMarker !in name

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
    val url: String,
)

@Serializable
data class SourceConfig(
    @SerialName("api_site") val apiSite: Map<String, SourceSite> = emptyMap()
)

@Serializable
data class SourceSite(
    val name: String,
    val api: String,
    @Transient val key: String? = null,
    @Transient val ambiguousName: Boolean = false,
) {
    val id: String get() = key ?: name
}

@Serializable
data class VideoWork(
    val id: String, val title: String, val sources: List<SearchResult>,
    @SerialName("display_source") val displaySourceId: String,
) {
    val displaySource: SearchResult get() = sources.firstOrNull { it.resourceId.key == displaySourceId } ?: sources.first()
    internal val libraryName by lazy { libraryTitle(title) }
    internal val libraryId by lazy {
        val source = displaySource
        val name = if (title == source.vodName) libraryName else libraryTitle(source.vodName)
        if (name == source.vodName || id != workId(source)) id else workId(source.copy(vodName = name))
    }
    val orderedSources: List<SearchResult>
        get() {
            val first = displaySource
            return listOf(first) + sources.filter { it.resourceId != first.resourceId }
        }
}

@Serializable
data class PlaybackSource(val id: String, val name: String, val episodes: List<EpisodeLink>) {
    fun bookmarkedIndex(bookmark: PlaybackBookmark?): Int? {
        if (bookmark?.line != id) return null
        val savedIndex = bookmark.index ?: return null
        if (episodes.getOrNull(savedIndex)?.name == bookmark.episode) return savedIndex
        if (bookmark.episode.isBlank() || bookmark.unique != true) return null
        return episodes.indices.singleOrNull { episodes[it].name == bookmark.episode }
    }

    fun position(positions: Map<String, Long>?, index: Int): Long {
        val name = episodes.getOrNull(index)?.name ?: return 0
        if (positions == null) return 0
        val unique = episodes.hasUniqueName(index)
        return positions[episodePositionKey(name, index, unique)] ?: positions[episodePositionKey(name, index)] ?: 0
    }

    fun resumeEpisodeIndex(bookmark: PlaybackBookmark?): Int = bookmarkedIndex(bookmark) ?: 0
}

fun preferredLineIndex(lines: List<PlaybackSource>, bookmark: PlaybackBookmark?): Int {
    val remembered = lines.indexOfFirst { it.id == bookmark?.line }
    if (remembered >= 0) return remembered
    return lines.indexOfFirst { line ->
        line.episodes.isNotEmpty() && line.episodes.all { episode ->
            val path = episode.url.substringBefore('?').substringBefore('#')
            catalogRules.preferredMediaSuffixes.any { path.endsWith(it, ignoreCase = true) }
        }
    }.coerceAtLeast(0)
}

private val taggedAlias = Regex(catalogRules.taggedAlias, RegexOption.IGNORE_CASE)
private val taggedYear = Regex(catalogRules.taggedYear)
private val yearWithUnit = Regex(catalogRules.yearWithUnit)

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

private fun workIdentity(title: String, year: String, resourceKey: String): String {
    val normalizedTitle = buildString(title.length) {
        for (i in 0 until title.length) {
            val ch = title[i]
            if (!isIdentityWhitespace(ch)) append(ch.lowercaseChar())
        }
    }
    if (normalizedTitle.isEmpty() || year.isEmpty()) {
        return buildString(resourceKey.length + 10) {
            append("[null,")
            appendJsonString(this, resourceKey)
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
        if (main.isNotEmpty()) return workIdentity(main, tagged.groupValues[1], source.resourceId.key)
    }
    return workIdentity(withoutAlias, year, source.resourceId.key)
}

internal class WorkIndex(private val sourceOrder: Map<String, Int>) {
    private class Group(val index: Int, val display: SearchResult) {
        val sources = mutableListOf<SearchResult>()
    }

    private val seen = mutableSetOf<ResourceId>()
    private val groups = mutableMapOf<String, Group>()
    private val changed = mutableMapOf<String, Group>()
    private var published = emptyList<VideoWork>()
    val sourceCount get() = seen.size
    operator fun contains(id: ResourceId) = id in seen

    fun addPage(page: List<SearchResult>) {
        for (result in page) {
            if (!seen.add(result.resourceId)) continue
            val id = workId(result)
            val group = groups.getOrPut(id) { Group(groups.size, result) }
            group.sources.add(result)
            changed[id] = group
        }
    }

    fun snapshot(): List<VideoWork> {
        if (changed.isEmpty()) return published
        val works = ArrayList<VideoWork>(groups.size)
        works.addAll(published)
        for ((id, group) in changed) {
            val sources = group.sources
            if (sources.size > 1 && sourceOrder.isNotEmpty()) sources.sortBy { sourceOrder[it.siteId] ?: Int.MAX_VALUE }
            val work = VideoWork(id, group.display.vodName, sources.toList(), group.display.resourceId.key)
            if (group.index == works.size) works.add(work) else works[group.index] = work
        }
        changed.clear()
        published = works
        return works
    }
}

@Serializable
data class PlaybackBookmark(val line: String, val episode: String, val index: Int? = null, val unique: Boolean? = null)

fun episodePositionKey(name: String, index: Int, unique: Boolean? = null): String =
    if (unique == true && name.isNotBlank()) "unique:$name" else "${name.length}:$name:$index"

data class RecentPlayback(
    val workId: String, val source: SearchResult, val bookmark: PlaybackBookmark,
    val positions: Map<String, Map<String, Long>>, val progressPercent: Int?, val playedAt: Long,
    val cardSource: SearchResult = source, val cardPoster: String? = null,
) {
    val positionMillis: Long get() = positions[bookmark.line]?.let { line ->
        bookmark.index?.let {
            line[episodePositionKey(bookmark.episode, it, bookmark.unique)] ?: line[episodePositionKey(bookmark.episode, it)]
        }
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
