package art.anjing.tigertv.core

import art.anjing.tigertv.domain.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

const val SHELF_SITE = "local:shelf"

private fun MutableMap<String, Int>.addUnique(key: String, index: Int) {
    this[key] = if (key in this) -1 else index
}

private fun libraryKey(source: SearchResult) = workId(source.copy(vodName = libraryTitle(source.vodName)))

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
        val byResource = mutableMapOf<String, Int>()
        val byId = mutableMapOf<String, Int>()
        val byTitle = mutableMapOf<String, Int>()
        @kotlin.concurrent.Volatile private var lastSearch: Pair<String, List<Int>>? = null

        init {
            for (i in index.entries.indices) {
                byResource.addUnique(index.entries[i].source.resourceId.key, i)
                for (id in keys[i]) byId.addUnique(id, i)
                byTitle.addUnique(titles[i], i)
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
        val works = response.works
        val positions = mutableMapOf<String, Int>()
        val titlePositions = mutableMapOf<String, Int>()
        val candidates = mutableSetOf<Int>()
        val localHits = state.search(response.keyword)
        val added = mutableSetOf<String>()
        for ((index, work) in works.withIndex()) {
            val key = work.libraryId
            if (localHits.isNotEmpty() && key in state.byResource) added.add(key)
            state.byId[key]?.takeIf { it >= 0 }?.let {
                candidates.add(it)
                positions.addUnique(key, index)
            }
            val title = work.libraryName
            state.byTitle[title]?.takeIf { it >= 0 }?.let {
                candidates.add(it)
                titlePositions.addUnique(title, index)
            }
        }
        if (candidates.isEmpty() && localHits.isEmpty()) return response
        val merged = works.toMutableList()
        val attached = mutableSetOf<Int>()
        for (i in candidates.sorted()) {
            val source = entries[i].source
            val keys = state.keys[i]
            val titleKey = state.titles[i]
            val position = if (source.vodYear.isBlank()) titlePositions[titleKey]
                else keys.mapNotNull { positions[it]?.takeIf { pos -> pos >= 0 } }.distinct().singleOrNull()
            val unique = if (source.vodYear.isBlank()) state.byTitle[titleKey] == i else keys.all { state.byId[it] == i }
            if (position != null && position >= 0 && unique) {
                val work = merged[position]
                if (work.sources.none { it.resourceId == source.resourceId }) {
                    merged[position] = work.copy(sources = work.sources + source)
                }
                attached.add(i)
            }
        }
        for (i in localHits) {
            if (i in attached) continue
            val source = entries[i].source
            if (added.add(source.resourceId.key)) {
                merged.add(VideoWork(source.resourceId.key, source.vodName, listOf(source), source.resourceId.key))
            }
        }
        return response.copy(works = merged)
    }

    suspend fun fetch(id: Int): FetchResponse {
        val current = checkNotNull(config)
        if (prepared == null) refresh()
        check(config === current)
        val state = checkNotNull(prepared)
        val key = ResourceId.forSite(SHELF_SITE, id).key
        val position = checkNotNull(state.byResource[key]?.takeIf { it >= 0 })
        val source = state.index.entries[position].source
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
