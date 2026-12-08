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
    private val network: Network,
    private val clock: () -> Long,
    private val searchCacheTtlMillis: Long,
    private val log: suspend (String, Exception) -> Unit,
) {
    private val searchCacheMutex = Mutex()
    private val searchCache = linkedMapOf<String, Pair<Long, SearchResponse>>()

    internal suspend fun list(site: SourceSite, parameters: Map<String, String>): List<JsonObject> =
        parseVodList(network.get(apiUrl(site.api, parameters)))

    suspend fun search(
        keyword: String,
        previous: List<VideoWork> = emptyList(),
        onUpdate: (suspend (SearchResponse) -> Unit)? = null,
    ): SearchResponse {
        val cached = searchCacheMutex.withLock {
            searchCache.entries.removeAll { clock() - it.value.first !in 0 until searchCacheTtlMillis }
            searchCache[keyword]?.second
        }
        if (cached != null) {
            val ordered = if (previous.isEmpty()) cached else cached.copy(works = mergeSearchWorks(previous, cached.works))
            return ordered.also { onUpdate?.invoke(it) }
        }
        val sites = configStore.load().apiSite.values
        val sourceOrder = sites.mapIndexed { index, site -> site.id to index }.toMap()
        val index = WorkIndex(sourceOrder)
        val indexMutex = Mutex()
        val publishMutex = Mutex()
        val concurrency = Semaphore(networkTimeouts.searchConcurrency)
        val successfulSites = mutableSetOf<String>()
        var snapshotVersion = 0L
        var publishedVersion = 0L

        fun merge(response: SearchResponse) = if (previous.isEmpty()) response else response.copy(works = mergeSearchWorks(
            previous, response.works,
            sourceOrder = sourceOrder,
            keepSource = { it.siteId in sourceOrder && it.siteId !in successfulSites },
        ))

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
                                searchSite(site, keyword) { page ->
                                    val snapshot = indexMutex.withLock {
                                        val previousCount = index.sourceCount
                                        index.addPage(page)
                                        if (onUpdate != null && index.sourceCount > previousCount) {
                                            ++snapshotVersion to merge(SearchResponse(keyword, index.snapshot()))
                                        } else null
                                    }
                                    publish(snapshot)
                                }
                                true
                            }
                            check(complete == true) { "站点搜索超过 ${networkTimeouts.searchSiteMs / 1000} 秒" }
                            indexMutex.withLock { successfulSites += site.id }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            log(site.name, e)
                        }
                    }
                }
            }.awaitAll()
        }
        check(successfulSites.isNotEmpty() || index.sourceCount > 0) { "资源暂不可用" }
        val response = SearchResponse(keyword, index.snapshot(), sites.size - successfulSites.size)
        searchCacheMutex.withLock {
            if (searchCacheTtlMillis > 0 && successfulSites.size == sites.size && index.sourceCount <= productDefaults.searchCacheMaxResults) {
                searchCache.remove(keyword)
                searchCache[keyword] = clock() to response
                while (searchCache.size > productDefaults.searchCacheMaxEntries || searchCache.values.sumOf { entry ->
                    entry.second.works.sumOf { it.sources.size }
                } > productDefaults.searchCacheMaxResults) searchCache.remove(searchCache.keys.first())
            }
        }
        return merge(response)
    }

    private suspend fun searchSite(
        site: SourceSite, keyword: String,
        onPage: suspend (List<SearchResult>) -> Unit,
    ) {
        val seen = mutableSetOf<Int>()
        var page = 1
        do {
            // detail supports wd too and supplies year/type/poster needed for safe aggregation.
            val raw = network.get(apiUrl(site.api, mapOf("ac" to "detail", "wd" to keyword, "pg" to page.toString(), "pagesize" to productDefaults.searchPageSize.toString())))
            val response = wireJson.decodeFromString<SearchPage>(raw)
            val batch = response.results(site)
            val added = batch.filter { seen.add(it.vodId) }
            val pageCount = response.pageCount()
            if (added.isNotEmpty()) onPage(added)
            if (batch.isEmpty() || page >= pageCount) break
            page++
            check(page <= productDefaults.searchMaxPages) { "搜索分页超过 ${productDefaults.searchMaxPages} 页" }
        } while (true)
    }

    internal suspend fun resolveSite(source: SearchResult): SourceSite {
        val apiSite = configStore.load().apiSite
        val site = if (source.siteKey != null) apiSite[source.siteKey]
        else apiSite.values.singleOrNull { it.name == source.site }
        return site ?: error("未找到指定站点: ${source.site}")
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

    internal suspend fun cover(source: SearchResult): String? =
        resourceRow(resolveSite(source), source.vodId)?.text("vod_pic")?.trim()?.takeIf { it.isNotEmpty() }?.let(::normalizeUrl)

    private suspend fun resourceRow(site: SourceSite, vodId: Int): JsonObject? {
        check(vodId > 0) { "vod_id 必须大于 0" }
        return list(site, mapOf("ac" to "detail", "ids" to vodId.toString()))
            .firstOrNull { runCatching { it.vodId() }.getOrNull() == vodId }
    }

    private suspend fun fetch(site: SourceSite, vodId: Int): FetchResponse {
        val item = resourceRow(site, vodId) ?: error("未找到该视频: $vodId")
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
}
