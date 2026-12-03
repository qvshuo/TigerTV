package art.anjing.tigertv.core

import art.anjing.tigertv.domain.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject

class CatalogClient internal constructor(
    private val configStore: SourceConfigStore,
    internal val network: Network,
    private val clock: () -> Long,
    private val searchCacheTtlMillis: Long,
    private val log: suspend (String, Exception) -> Unit,
) {
    private val searchCacheMutex = Mutex()
    private val searchCache = linkedMapOf<String, Pair<Long, SearchResponse>>()

    internal suspend fun list(site: SourceSite, parameters: Map<String, String>): List<JsonObject> =
        parseVodList(network.get(apiUrl(site.api, parameters)))

    suspend fun search(keyword: String, onUpdate: (suspend (SearchResponse) -> Unit)? = null): SearchResponse {
        val cached = searchCacheMutex.withLock {
            searchCache.entries.removeAll { clock() - it.value.first !in 0 until searchCacheTtlMillis }
            searchCache[keyword]?.second
        }
        if (cached != null) return cached.also { onUpdate?.invoke(it) }
        val sites = configStore.load().apiSite.values
        val sourceOrder = sites.mapIndexed { index, site -> site.id to index }.toMap()
        val index = WorkIndex(sourceOrder)
        val indexMutex = Mutex()
        val publishMutex = Mutex()
        val concurrency = Semaphore(networkTimeouts.searchConcurrency)
        var successfulSites = 0
        var snapshotVersion = 0L
        var publishedVersion = 0L
        val settledSites = mutableSetOf<String>()

        suspend fun publish(versioned: Pair<Long, SearchResponse>?) {
            if (onUpdate == null || versioned == null) return
            publishMutex.withLock {
                if (versioned.first > publishedVersion) {
                    publishedVersion = versioned.first
                    onUpdate(versioned.second)
                }
            }
        }

        coroutineScope {
            sites.map { site ->
                async {
                    concurrency.withPermit {
                        try {
                            val complete = withTimeoutOrNull(networkTimeouts.searchSiteMs) {
                                searchSite(site, keyword) { page, complete ->
                                    val snapshot = indexMutex.withLock {
                                        index.addPage(page)
                                        if (complete) settledSites += site.id
                                        if (onUpdate != null && index.sourceCount > 0) {
                                            ++snapshotVersion to SearchResponse(keyword, index.snapshot(), settledSites.toSet())
                                        } else null
                                    }
                                    publish(snapshot)
                                }
                                true
                            }
                            check(complete == true) { "站点搜索超过 ${networkTimeouts.searchSiteMs / 1000} 秒" }
                            indexMutex.withLock { successfulSites++ }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            log(site.name, e)
                        }
                        val snapshot = indexMutex.withLock {
                            if (settledSites.add(site.id) && onUpdate != null && index.sourceCount > 0) {
                                ++snapshotVersion to SearchResponse(keyword, index.snapshot(), settledSites.toSet())
                            } else null
                        }
                        publish(snapshot)
                    }
                }
            }.awaitAll()
        }
        check(successfulSites > 0 || index.sourceCount > 0) { "所有资源搜索失败" }
        val response = SearchResponse(keyword, index.snapshot(), settledSites.toSet(), sites.size - successfulSites)
        searchCacheMutex.withLock {
            if (searchCacheTtlMillis > 0 && successfulSites == sites.size && index.sourceCount <= MAX_CACHED_RESULTS) {
                searchCache.remove(keyword)
                searchCache[keyword] = clock() to response
                while (searchCache.size > MAX_CACHED_SEARCHES || searchCache.values.sumOf { entry ->
                    entry.second.works.sumOf { it.sources.size }
                } > MAX_CACHED_RESULTS) searchCache.remove(searchCache.keys.first())
            }
        }
        return response
    }

    private suspend fun searchSite(
        site: SourceSite, keyword: String,
        onPage: suspend (List<SearchResult>, Boolean) -> Unit,
    ) {
        val seen = mutableSetOf<Int>()
        var page = 1
        do {
            // detail supports wd too and supplies year/type/poster needed for safe aggregation.
            val raw = network.get(apiUrl(site.api, mapOf("ac" to "detail", "wd" to keyword, "pg" to page.toString(), "pagesize" to "100")))
            val response = wireJson.decodeFromString<SearchPage>(raw)
            val batch = response.results(site)
            val added = batch.filter { seen.add(it.vodId) }
            val pageCount = response.pageCount()
            val complete = batch.isEmpty() || page >= pageCount
            if (added.isNotEmpty() || complete) onPage(added, complete)
            if (complete) break
            page++
            check(page <= 100) { "搜索分页超过 100 页" }
        } while (true)
    }

    internal suspend fun resolveSite(source: SearchResult): SourceSite {
        val apiSite = configStore.load().apiSite
        return (source.siteKey?.let(apiSite::get) ?: apiSite.values.singleOrNull { it.name == source.site })
            ?: error("未找到指定站点: ${source.site}")
    }

    suspend fun fetch(siteName: String, vodId: Int): FetchResponse {
        val sites = configStore.load().apiSite.values
        val matches = sites.filter { it.name == siteName }
        check(matches.size <= 1) { "站名不唯一: $siteName，请指定来源键: ${matches.joinToString(", ") { it.id }}" }
        val site = matches.singleOrNull()
            ?: error("未找到站点: $siteName\n可用站点: ${sites.map { it.name }.distinct().sorted().joinToString(", ")}")
        return fetch(site, vodId)
    }

    suspend fun fetchBySiteKey(siteKey: String, vodId: Int): FetchResponse {
        val site = configStore.load().apiSite[siteKey] ?: error("未找到来源键: $siteKey")
        return fetch(site, vodId)
    }

    suspend fun fetch(source: SearchResult): FetchResponse = fetch(resolveSite(source), source.vodId)

    private suspend fun fetch(site: SourceSite, vodId: Int): FetchResponse {
        check(vodId > 0) { "vod_id 必须大于 0" }
        val item = list(site, mapOf("ac" to "detail", "ids" to vodId.toString()))
            .firstOrNull { it.vodId() == vodId } ?: error("未找到该视频: $vodId")
        return FetchResponse(
            vodId, site.name,
            vodName = item.text("vod_name"), vodPic = item.text("vod_pic"), vodYear = item.text("vod_year"),
            typeName = item.text("type_name"), vodRemarks = item.text("vod_remarks"),
            vodContent = plainDescription(item.text("vod_content")), vodActor = item.text("vod_actor"),
            vodDirector = item.text("vod_director"), vodArea = item.text("vod_area"), vodLang = item.text("vod_lang"),
            playSources = parsePlaybackSources(item.text("vod_play_url"), item.text("vod_play_from")),
            downloadSources = parsePlaybackSources(item.text("vod_down_url"), item.text("vod_down_from"))
        )
    }

    private companion object {
        const val MAX_CACHED_SEARCHES = 5
        const val MAX_CACHED_RESULTS = 10_000
    }
}
