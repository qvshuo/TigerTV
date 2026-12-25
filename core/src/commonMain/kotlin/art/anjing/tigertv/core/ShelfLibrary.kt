package art.anjing.tigertv.core

import art.anjing.tigertv.domain.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

const val SHELF_SITE = "local:shelf"

private val seasonRules by lazy { wireJson.decodeFromString<Map<String, String>>(seasonsJson) }
private val seasonTag by lazy { Regex(seasonRules.getValue("pattern"), RegexOption.IGNORE_CASE) }

private val chineseTen = Regex("[一二三四五六七八九]?十[一二三四五六七八九]?")

fun libraryTitle(raw: String, folder: Int? = null): String {
    val title = raw.trim()
    val match = seasonTag.find(title)
    val base = match?.let { title.take(it.range.first).trim() }.orEmpty().ifEmpty { title }
    val rawNumber = match?.value?.filter { it.isDigit() || it in seasonRules.getValue("digits") || it == '十' }.orEmpty()
    val digits = seasonRules.getValue("digits")
    val number = rawNumber.toIntOrNull() ?: when {
        rawNumber.length == 1 && rawNumber != "十" -> digits.indexOf(rawNumber)
        chineseTen.matches(rawNumber) ->
            digits.indexOf(rawNumber.substringBefore("十").ifEmpty { "一" }) * 10 +
                digits.indexOf(rawNumber.substringAfter("十").ifEmpty { "零" })
        else -> null
    }
    if (number != null && folder != null && folder != number) return title
    return when (val season = folder ?: number) {
        null -> title
        0 -> "$base 特别篇"
        1 -> base
        else -> "$base 第${season}季"
    }
}

private fun libraryKey(source: SearchResult) = workId(source.copy(vodName = libraryTitle(source.vodName)))

private val numberedEpisode by lazy { Regex(seasonRules.getValue("episodePattern")) }

fun episodeNumber(label: String) = numberedEpisode.matchEntire(label.substringBefore(" · "))?.groupValues?.get(1)?.toIntOrNull()

fun findFallbackEpisode(label: String, lines: List<PlaybackSource>): Pair<PlaybackSource, Int>? {
    if (label.isBlank()) return null
    val cleanLabel = label.substringBefore(" · ")
    val number = episodeNumber(cleanLabel)
    for (line in lines) {
        val indices = line.episodes.indices
        val exact = indices.filter { line.episodes[it].name == label }
        val index = when {
            exact.isNotEmpty() -> exact.singleOrNull()
            cleanLabel == "正片" && line.episodes.size == 1 -> 0
            else -> indices.singleOrNull {
                val name = line.episodes[it].name
                name == cleanLabel || (number != null && episodeNumber(name) == number)
            }
        }
        if (index != null) return line to index
    }
    return null
}

class ShelfLibrary internal constructor(
    private val network: Network,
    private val storage: Storage,
    private val cache: String,
    private val clock: () -> Long = ::nowMillis,
) {
    class Config(server: String) {
        val server = server.trim().trimEnd('/')
        init {
            require(Regex("""https?://[^/?#@\\\s]+(?:/[^?#@\\\s]*)?""").matches(this.server))
        }
    }

    @Serializable
    private data class Entry(val source: SearchResult, val alias: String = "") {
        fun keys() = buildSet {
            add(libraryKey(source))
            if (alias.isNotBlank()) add(libraryKey(source.copy(vodName = alias)))
        }
    }

    @Serializable
    private data class Index(val server: String, val at: Long, val entries: List<Entry>)

    private class PreparedIndex(val index: Index) {
        val keys = index.entries.map { it.keys() }
        val titles = index.entries.map { libraryTitle(it.source.vodName) }
        val byId = mutableMapOf<String, Int>()
        val byTitle = mutableMapOf<String, Int>()
        @kotlin.concurrent.Volatile private var lastSearch: Pair<String, List<Int>>? = null

        init {
            for (i in index.entries.indices) {
                for (id in keys[i]) byId[id] = if (id in byId) -1 else i
                val title = titles[i]
                byTitle[title] = if (title in byTitle) -1 else i
            }
        }

        fun search(query: String): List<Int> {
            lastSearch?.let { if (it.first == query) return it.second }
            val hits = index.entries.indices.filter {
                val entry = index.entries[it]
                entry.source.vodName.contains(query, ignoreCase = true) || entry.alias.contains(query, ignoreCase = true)
            }
            lastSearch = query to hits
            return hits
        }
    }

    private val refreshMutex = Mutex()
    @kotlin.concurrent.Volatile private var prepared: PreparedIndex? = null
    @kotlin.concurrent.Volatile var config: Config? = null
        private set

    fun configure(value: Config?) {
        if (value?.server == config?.server) return
        config = value
        if (value?.server != prepared?.index?.server) prepared = null
    }

    suspend fun refresh(force: Boolean = false) = refreshMutex.withLock {
        val current = config ?: return@withLock
        val cached = prepared?.index ?: cacheRead { storage.read(cache)?.let { wireJson.decodeFromString<Index>(it) } }
        if (config !== current) return@withLock
        if (cached?.server == current.server) {
            if (prepared == null) prepared = PreparedIndex(cached)
            if (!force && clock() - cached.at in 0 until productDefaults.shelfIndexTtlMs) return@withLock
        }
        val rows = wireJson.parseToJsonElement(network.get(current.server + "/api/library")).jsonArray
        val entries = rows.map {
            val row = it.jsonObject
            Entry(SearchResult(
                "TigerShelf", row.getValue("id").jsonPrimitive.int, row.text("title"),
                vodYear = row.text("year"), vodPic = row.text("poster"),
                typeName = row.text("category"), siteKey = SHELF_SITE,
            ), row.text("alias"))
        }
        if (config !== current) return@withLock
        val fresh = Index(current.server, clock(), entries)
        prepared = PreparedIndex(fresh)
        cacheRead { storage.writeAtomic(cache, wireJson.encodeToString(fresh)) }
    }

    fun merge(response: SearchResponse): SearchResponse {
        val state = prepared ?: return response
        val entries = state.index.entries
        if (entries.isEmpty()) return response
        val works = response.works.toMutableList()
        val positions = response.works.indices.groupBy {
            val work = response.works[it]
            if (work.id == workId(work.displaySource)) libraryKey(work.displaySource) else work.id
        }.mapValues { it.value.singleOrNull() }
        val titlePositions = response.works.indices.groupBy { libraryTitle(response.works[it].title) }
            .mapValues { it.value.singleOrNull() }
        val added = positions.keys.toMutableSet()
        val candidates = mutableSetOf<Int>()
        positions.keys.mapNotNullTo(candidates) { state.byId[it] }
        titlePositions.keys.mapNotNullTo(candidates) { state.byTitle[it] }
        candidates.remove(-1)
        val attached = mutableSetOf<Int>()
        for (i in candidates.sorted()) {
            val source = entries[i].source
            val keys = state.keys[i]
            val titleKey = state.titles[i]
            val position = if (source.vodYear.isBlank()) titlePositions[titleKey]
                else keys.mapNotNull { positions[it] }.distinct().singleOrNull()
            val unique = if (source.vodYear.isBlank()) state.byTitle[titleKey] == i else keys.all { state.byId[it] == i }
            if (position != null && unique) {
                val work = works[position]
                if (work.sources.none { it.resourceId == source.resourceId }) {
                    works[position] = work.copy(sources = work.sources + source)
                }
                attached.add(i)
            }
        }
        for (i in state.search(response.keyword)) {
            if (i in attached) continue
            val source = entries[i].source
            if (added.add(source.coverKey)) {
                works.add(VideoWork(source.coverKey, source.vodName, listOf(source), source.coverKey))
            }
        }
        return response.copy(works = works)
    }

    suspend fun fetch(id: Int): FetchResponse {
        val current = checkNotNull(config)
        if (prepared == null) refresh()
        check(config === current)
        val entry = checkNotNull(prepared?.index?.entries?.singleOrNull { it.source.vodId == id })
        val source = entry.source
        val rows = wireJson.parseToJsonElement(network.get(current.server + "/api/library/$id", networkTimeouts.shelfDetailMs)).jsonArray
        check(config === current && rows.isNotEmpty())
        val episodes = rows.map {
            val row = it.jsonObject
            val path = row.text("url")
            require(path.startsWith("/api/media/") && '/' !in path.removePrefix("/api/media/") && '\\' !in path)
            EpisodeLink(row.text("name"), current.server + path)
        }
        return FetchResponse(
            id, source.site, source.vodName, vodYear = source.vodYear, vodPic = source.vodPic,
            playSources = listOf(PlaybackSource("library", "TigerShelf", episodes)),
            downloadSources = emptyList(),
        )
    }
}
