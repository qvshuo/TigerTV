package art.anjing.tigertv.core

import art.anjing.tigertv.domain.*
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.delay
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.*

private fun aggregateWorks(results: List<SearchResult>): List<VideoWork> =
    WorkIndex(emptyMap()).apply { addPage(results) }.snapshot()

class WorkDetailTest {
    @Test fun shelfProgressFollowsTheResourceAcrossLibraryAndSearch() = runTest {
        val history = HistoryStore("history", MemoryStorage(), { 1L }) { _, error -> throw error }
        val source = SearchResult("TigerShelf", 7, "作品", siteKey = SHELF_SITE)
        val key = source.resourceId.key
        val line = PlaybackSource("library", "", listOf(EpisodeLink("第1集", "one")))
        suspend fun play(id: String, position: Long) {
            history.recordPlayback(id, source.site, line.id, "第1集", source, 0)
            history.recordPlaybackPosition(id, source.site, line.id, "第1集", position, sourceKey = key, index = 0)
        }
        play(key, 12000L)
        assertEquals(12000L, history.snapshot().position("work", source, line, 0))
        play("work", 35000L)
        assertEquals(35000L, history.snapshot().position(key, source, line, 0))
        play(key, 42000L)
        assertEquals(42000L, history.snapshot().position("work", source, line, 0))
        val online = SearchResult("在线", 8, "作品")
        history.recordPlayback(key, online.site, "0", "第2集", online, 1)
        assertEquals("第2集", history.snapshot().bookmark("work", online)?.episode)
        assertEquals("work", history.snapshot().recent().single().workId)
    }

    @Test fun searchPublishesFirstPageBeforeTheSecondPageSettles() = runTest {
        val store = MemoryStorage().apply { files["source"] = """{"api_site":{"a":{"name":"🎬甲","api":"https://site.test"}}}""" }
        val updates = mutableListOf<SearchResponse>()
        val core = CoreService("cache", "source", store, configureClient(HttpClient(testEngine { request ->
            val second = request.url.parameters["pg"] == "2"
            if (second) {
                assertEquals(listOf("首页作品"), updates.single().works.map { it.title })
            }
            val name = if (second) "次页作品" else "首页作品"
            respond("""{"code":1,"pagecount":2,"list":[{"vod_id":${if (second) 2 else 1},"vod_name":"$name","vod_year":"2026"}]}""")
        })))
        try {
            val result = core.catalog.search("作品") { updates += it }
            assertEquals(listOf("首页作品", "次页作品"), result.works.map { it.title })
        } finally { core.close() }
    }

    @Test fun searchPublishesFastSitesBeforeSlowSitesAndKeepsConfiguredOrder() = runTest {
        val store = MemoryStorage().apply { files["source"] = """{"api_site":{"a":{"name":"🎬慢","api":"https://slow.test"},"b":{"name":"🎬快","api":"https://fast.test"}}}""" }
        val updates = mutableListOf<SearchResponse>()
        val core = CoreService("cache", "source", store, configureClient(HttpClient(testEngine {
            if (it.url.host == "slow.test") delay(1000)
            respond("""{"code":1,"list":[{"vod_id":1,"vod_name":"逐玉","vod_year":"2026"}]}""")
        })))
        try {
            val result = core.catalog.search("逐玉") { updates += it }
            assertEquals(listOf("🎬快"), updates.first().works.single().sources.map { it.site })
            assertEquals(listOf("🎬慢", "🎬快"), result.works.single().sources.map { it.site })
            core.history.recordPlayback(result.works.single().id, "🎬快", "0", "第二集",
                result.works.single().sources.last(), index = 1)
            val cached = core.catalog.search("逐玉").works.single()
            val history = core.history.snapshot()
            assertEquals(PlaybackBookmark("0", "第二集", 1), history.bookmark(cached.id, cached.sources.last()))
            assertEquals("🎬快", history.preferredSource(cached).site)
            assertEquals(result.works.single(), cached)
            assertEquals("🎬快", cached.displaySource.site)
            assertEquals("🎬快", result.works.single().displaySource.site)
        } finally { core.close() }
    }

    @Test fun equalSiteNamesAndIdsKeepSeparateDetailsAndViewingRecords() = runTest {
        val store = MemoryStorage().apply {
            files["source"] = """{"api_site":{"a":{"name":"🎬同名","api":"https://a.test"},"b":{"name":"🎬同名","api":"https://b.test"}}}"""
        }
        val core = CoreService("cache", "source", store, configureClient(HttpClient(testEngine { request ->
            val line = if (request.url.host == "a.test") "甲" else "乙"
            respond("""{"code":1,"list":[{"vod_id":1,"vod_name":"作品","vod_year":"2026","vod_play_url":"第一集${'$'}https://media.test/$line.mp4","vod_play_from":"$line"}]}""")
        })))
        try {
            val work = core.catalog.search("作品").works.single()
            val (a, b) = work.sources
            assertEquals(listOf("a", "b"), work.sources.map { it.siteId })
            assertEquals("甲", core.catalog.fetch(a).playSources.single().name)
            assertEquals("乙", core.catalog.fetch(b).playSources.single().name)
            assertFailsWith<IllegalStateException> { core.catalog.fetch(a.site, a.vodId) }
            assertEquals("乙", core.catalog.fetchBySiteKey("b", b.vodId).playSources.single().name)
            core.history.recordPlayback(work.id, a.site, "0", "第一集", a, index = 0)
            core.history.recordPlaybackPosition(work.id, a.site, "0", "第一集", 12_345L, sourceKey = a.resourceId.key, index = 0)
            val line = PlaybackSource("0", "", listOf(EpisodeLink("第一集", "")))
            val saved = core.history.snapshot()
            assertEquals(PlaybackBookmark("0", "第一集", 0), saved.bookmark(work.id, a))
            assertEquals(12_345L, saved.position(work.id, a, line, 0))
            assertNull(saved.bookmark(work.id, b))
            core.history.recordPlayback(work.id, b.site, "0", "第一集", b, index = 0)
            val history = core.history.snapshot()
            assertEquals(b, history.preferredSource(work))
            assertEquals(b, history.recent().first { it.workId == work.id }.source)
        } finally { core.close() }
    }

    @Test fun searchCacheEvictsOldQueriesAndExpiredEntries() = runTest {
        val store = MemoryStorage().apply { files["source"] = """{"api_site":{"a":{"name":"🎬一","api":"https://a.test"}}}""" }
        var requests = 0
        var now = 0L
        val core = CoreService("cache", "source", store, configureClient(HttpClient(testEngine {
            requests++
            respond("""{"code":1,"list":[{"vod_id":1,"vod_name":"剧"}]}""")
        })), clock = { now })
        try {
            repeat(6) { core.catalog.search(it.toString()) }
            core.catalog.search("5")
            assertEquals(6, requests)
            core.catalog.search("0")
            assertEquals(7, requests)
            now = 600_000
            core.catalog.search("0")
            assertEquals(8, requests)
        } finally { core.close() }
    }

    @Test fun schemaRequiresGroupedResultsAndLines() {
        assertFails { wireJson.decodeFromString<SearchResponse>("""{"keyword":"x","results":[]}""") }
        assertFails { wireJson.decodeFromString<FetchResponse>("""{"vod_id":1,"site":"A","vod_play_url":[],"vod_down_url":[]}""") }
        val json = wireJson.encodeToString(SearchResponse("x", emptyList()))
        assertEquals("""{"query":"x","works":[]}""", json)
    }

    @Test fun aLaterPageFailureKeepsEarlierResultsWithoutCaching() = runTest {
        val storage = MemoryStorage().apply {
            files["sources"] = """{"api_site":{"a":{"name":"🎬一","api":"https://a.test"}}}"""
        }
        var requests = 0
        val core = CoreService("cache", "sources", storage, configureClient(HttpClient(testEngine { request ->
            requests++
            if (request.url.parameters["pg"] == "1") {
                respond("""{"code":1,"pagecount":2,"list":[{"vod_id":1,"vod_name":"第一部"}]}""")
            } else respond("""{"code":0,"msg":"upstream failed"}""")
        })))
        try {
            assertEquals(listOf("第一部"), core.catalog.search("关键词").works.map { it.title })
            assertEquals(listOf("第一部"), core.catalog.search("关键词").works.map { it.title })
            assertEquals(4, requests)
        } finally { core.close() }
    }

    @Test fun mismatchedDetailIdIsRejected() = runTest {
        val store = MemoryStorage().apply { files["source"] = """{"api_site":{"a":{"name":"🎬一","api":"https://a.test"}}}""" }
        val core = CoreService("cache", "source", store, configureClient(HttpClient(testEngine {
            respond("""{"code":1,"list":[{"vod_id":999}]}""")
        })))
        try { assertFails { core.catalog.fetch("🎬一", 42) } }
        finally { core.close() }
    }

    @Test fun groupingUsesOnlyTitleAndYear() {
        val a = SearchResult("A", 1, "逐 玉", vodYear = "2026", typeName = "国产剧")
        val b = a.copy(site = "B", vodId = 99, vodName = "逐玉", typeName = "电视剧", vodPic = "https://pic.test/a.jpg")
        val works = aggregateWorks(listOf(a, b, a, a.copy(vodId = 2, vodYear = "2020"),
            a.copy(vodId = 3, typeName = "电影"), a.copy(vodId = 4, vodName = "逐玉第二季"),
            a.copy(vodId = 5, vodYear = "")))
        assertEquals(4, works.size)
        assertEquals(listOf(1, 99, 3), works.first().sources.map { it.vodId })
        assertEquals(a, works.first().sources.first())
        assertEquals(works, wireJson.decodeFromString<SearchResponse>(wireJson.encodeToString(SearchResponse("逐玉", aggregateWorks(listOf(a, b, a,
            a.copy(vodId = 2, vodYear = "2020"), a.copy(vodId = 3, typeName = "电影"),
            a.copy(vodId = 4, vodName = "逐玉第二季"), a.copy(vodId = 5, vodYear = "")))))).works)
        assertEquals(2, aggregateWorks(listOf(a.copy(vodName = ""), b.copy(vodName = ""))).size)
    }

    @Test fun emptyTitlesCannotCollideWithRealTitlesThatLookLikeSourceIdentities() {
        val sources = wireJson.decodeFromString<List<SearchResult>>(contractFixture("aggregation.sample.json"))
        val works = aggregateWorks(sources)
        assertEquals(3, works.size)
        assertEquals(listOf(1, 1, 2), works.map { it.sources.size })
        assertEquals(3, works.map { it.id }.toSet().size)
        assertEquals(sources, works.flatMap { it.sources })
    }

    @Test fun unnamedEpisodesCanPersistAndResumeWithoutRenamingApiMetadata() = runTest {
        val episode = parsePlaybackSources("${'$'}https://media.test/unnamed.mp4", "主线").single().episodes.single()
        assertEquals("", episode.name)
        val source = SearchResult("A", 1, "work")
        val store = MemoryStorage()
        val core = CoreService("cache", storage = store)
        try {
            core.history.recordPlayback("work", "A", "0", episode.name, source, 0)
            core.history.recordPlaybackPosition("work", "A", "0", episode.name, 1234, sourceKey = source.resourceId.key, index = 0)
            val work = wireJson.parseToJsonElement(store.files.getValue("cache/last-played-sources.json"))
                .jsonObject.getValue("byWork").jsonObject.getValue("work").jsonObject
            assertEquals("", work.getValue("resources").jsonObject.getValue(source.resourceId.key).jsonObject.text("episode"))
            assertEquals("1234", work.getValue("positions").jsonObject.getValue(source.resourceId.key).jsonObject
                .getValue("0").jsonObject.getValue("0::0").toString())
        } finally { core.close() }
    }

    @Test fun sourcePriorityUsesSuccessfulPlaybackAndConfiguredOrderWithoutLookingAtPosters() {
        val first = SearchResult("普通资源", 1, "同一作品", vodYear = "2026", vodPic = "https://example.test/poster.jpg")
        val second = first.copy(site = "🎬360 资源", vodId = 2, vodPic = "")
        val third = second.copy(site = "🎬红牛资源", vodId = 3)
        val work = aggregateWorks(listOf(first, second, third)).single()
        assertEquals(first, PlaybackHistory().preferredSource(work))
        assertEquals(second, PlaybackHistory(recentSite = second.site).preferredSource(work))
        assertEquals(third, PlaybackHistory(recentSite = third.site).preferredSource(work))
        val history = PlaybackHistory(third.site, mapOf(work.id to WorkPlayback(first.site, emptyMap(), sourceKey = first.resourceId.key)))
        assertEquals(first, history.preferredSource(work))
        assertEquals(third, history.preferredSource(work, listOf(second, third)))
    }

    @Test fun qualifiedPositionsSeparateDuplicateNamesAndSameSiteWorks() {
        val a = SearchResult("A", 1, "同一作品", vodYear = "2026")
        val b = a.copy(vodId = 2)
        val line = PlaybackSource("line", "", listOf(EpisodeLink("", "a"), EpisodeLink("", "b"), EpisodeLink("唯一", "c")))
        val work = aggregateWorks(listOf(a, b)).single()
        val history = PlaybackHistory(byWork = mapOf(work.id to WorkPlayback(a.site,
            resources = mapOf(a.resourceId.key to PlaybackBookmark("line", "", 1)),
            positions = mapOf(a.resourceId.key to mapOf("line" to mapOf(episodePositionKey("", 0) to 11L, episodePositionKey("", 1) to 22L))),
            sourceKey = b.resourceId.key,
        )))
        assertEquals(b, history.preferredSource(work))
        assertEquals(1, line.bookmarkedIndex(history.bookmark(work.id, a)))
        assertNull(line.bookmarkedIndex(PlaybackBookmark("line", "")))
        val reordered = line.copy(episodes = line.episodes.drop(1))
        assertNull(reordered.bookmarkedIndex(PlaybackBookmark("line", "", 1)))
        assertNull(reordered.bookmarkedIndex(PlaybackBookmark("line", "唯一", 2, unique = false)))
        assertEquals(1, reordered.bookmarkedIndex(PlaybackBookmark("line", "唯一", 2, unique = true)))
        assertEquals(0L, reordered.position(mapOf(episodePositionKey("唯一", 2) to 42L), 1))
        assertEquals(42L, reordered.position(mapOf(episodePositionKey("唯一", 2, unique = true) to 42L), 1))
        assertEquals(11L, history.position(work.id, a, line, 0))
        assertEquals(22L, history.position(work.id, a, line, 1))
        assertEquals(0L, history.position(work.id, b, line, 1))
    }

    @Test fun bookmarksPersistPerResourceAndRefreshCachedSearch() = runTest {
        val store = MemoryStorage().apply {
            files["source"] = """{"api_site":{"a":{"name":"🎬A","api":"https://a.test"},"b":{"name":"🎬B","api":"https://b.test"}}}"""
        }
        var requests = 0
        fun client() = configureClient(HttpClient(testEngine { request ->
            requests++
            val id = if (request.url.host == "a.test") 1 else 99
            respond("""{"code":1,"list":[{"vod_id":$id,"vod_name":"${request.url.parameters["wd"]}","vod_year":"2026"}]}""")
        }))
        val core = CoreService("cache", "source", store, client(), historyDirectory = "persistent")
        val work = core.catalog.search("同作").works.single()
        val a = work.sources.first { it.site == "🎬A" }
        val b = work.sources.first { it.site == "🎬B" }
        try {
            assertEquals("🎬A", core.history.snapshot().preferredSource(work).site)
            core.history.recordPlayback(work.id, "🎬B", "0", "第一集", b, index = 0)
            assertEquals("🎬B", core.history.snapshot().preferredSource(core.catalog.search("同作").works.single()).site)
            assertEquals(2, requests)
            val unwatched = core.catalog.search("其他关键词").works.single()
            assertNull(core.history.snapshot().work(unwatched.id)?.site)
            assertEquals("🎬B", core.history.snapshot().preferredSource(unwatched).site)
            core.history.recordPlayback(work.id, "🎬A", "2", "02", a, index = 1)
            core.history.recordPlaybackPosition(work.id, "🎬A", "2", "02", 12000, sourceKey = a.resourceId.key, index = 1)
            core.history.recordPlayback(work.id, "🎬A", "2", "03", a, index = 2)
            core.history.recordPlaybackPosition(work.id, "🎬A", "2", "03", 23000, sourceKey = a.resourceId.key, index = 2)
            core.history.recordPlaybackPosition(work.id, "🎬A", "3", "02", 34000, sourceKey = a.resourceId.key, index = 1)
            core.history.recordPlaybackPosition(work.id, "🎬B", "0", "第一集", 45000, sourceKey = b.resourceId.key, index = 0)
            val cached = core.catalog.search("同作").works.single()
            assertEquals(mapOf(a.resourceId.key to PlaybackBookmark("2", "03", 2), b.resourceId.key to PlaybackBookmark("0", "第一集", 0)), core.history.snapshot().work(cached.id)?.resources)
            val saved = wireJson.parseToJsonElement(store.files.getValue("persistent/last-played-sources.json")).jsonObject
            assertEquals("🎬A", saved.text("recentSite"))
            assertEquals(1, saved["byWork"]!!.jsonObject.size)
            val persisted = saved["byWork"]!!.jsonObject.getValue(work.id).jsonObject
            assertEquals("🎬A", persisted.text("site"))
            assertEquals(setOf(a.resourceId.key, b.resourceId.key), persisted.getValue("resources").jsonObject.keys)
        } finally { core.close() }
        store.files.keys.filter { it.startsWith("cache/") }.forEach { store.files.remove(it) }
        val restarted = CoreService("cache", "source", store, client(), historyDirectory = "persistent")
        try {
            val restored = checkNotNull(restarted.history.snapshot().work(work.id))
            assertEquals("🎬A", restored.site)
            assertEquals(mapOf(a.resourceId.key to PlaybackBookmark("2", "03", 2), b.resourceId.key to PlaybackBookmark("0", "第一集", 0)), restored.resources)
            assertEquals(mapOf(a.resourceId.key to mapOf("2" to mapOf(episodePositionKey("02", 1) to 12000L, episodePositionKey("03", 2) to 23000L), "3" to mapOf(episodePositionKey("02", 1) to 34000L)),
                b.resourceId.key to mapOf("0" to mapOf(episodePositionKey("第一集", 0) to 45000L))), restored.positions)
        }
        finally { restarted.close() }
    }

    @Test fun progressValidationCompletionAndIsolation() = runTest {
        val store = MemoryStorage()
        val core = CoreService("cache", storage = store, historyDirectory = "persistent")
        val sourceA = SearchResult("A", 1, "work")
        val sourceB = SearchResult("B", 2, "other")
        try {
            assertFailsWith<IllegalArgumentException> { core.history.recordPlaybackPosition("work", "A", "0", "一", -1, sourceKey = sourceA.resourceId.key, index = 0) }
            assertFailsWith<IllegalArgumentException> { core.history.recordPlaybackPosition("work", "A", "", "一", 100, sourceKey = sourceA.resourceId.key, index = 0) }
            core.history.recordPlaybackPosition("unplayed", "A", "0", "一", 100, sourceKey = sourceA.resourceId.key, index = 0)
            assertNull(store.files["persistent/last-played-sources.json"])
            core.history.recordPlayback("work", "A", "0", "一", sourceA, 0)
            core.history.recordPlaybackPosition("work", "A", "0", "一", 754000, sourceKey = sourceA.resourceId.key, index = 0)
            core.history.recordPlaybackPosition("work", "A", "2", "一", 45000, sourceKey = sourceA.resourceId.key, index = 0)
            core.history.recordPlayback("other", "B", "0", "一", sourceB, 0)
            core.history.recordPlaybackPosition("work", "A", "0", "一", 0, sourceKey = sourceA.resourceId.key, index = 0)
            val saved = wireJson.parseToJsonElement(store.files.getValue("persistent/last-played-sources.json")).jsonObject
            assertEquals("B", saved.text("recentSite"))
            val works = saved.getValue("byWork").jsonObject
            val positions = works.getValue("work").jsonObject.getValue("positions").jsonObject.getValue(sourceA.resourceId.key).jsonObject
            assertEquals("0", positions.getValue("0").jsonObject.getValue("1:一:0").toString())
            assertEquals("45000", positions.getValue("2").jsonObject.getValue("1:一:0").toString())
            assertEquals("{}", works.getValue("other").jsonObject.getValue("positions").toString())
        } finally { core.close() }
    }

    @Test fun cancelledPersistentReadsDoNotOverwritePlaybackState() = runTest {
        var writes = 0
        val store = object : Storage {
            override fun read(path: String): String? = throw kotlinx.coroutines.CancellationException("cancelled")
            override fun writeAtomic(path: String, text: String) { writes++ }
        }
        val core = CoreService("cache", storage = store)
        val source = SearchResult("A", 1, "work")
        try {
            assertFailsWith<kotlinx.coroutines.CancellationException> { core.history.recordPlayback("work", "A", "0", "one", source, 0) }
            assertFailsWith<kotlinx.coroutines.CancellationException> { core.history.recordPlaybackPosition("work", "A", "0", "one", 1000, sourceKey = source.resourceId.key, index = 0) }
            assertEquals(0, writes)
        } finally { core.close() }
    }

    @Test fun unchangedProgressAvoidsWritesAndStorageFailuresRemainRetryable() = runTest {
        val files = mutableMapOf<String, String>()
        val diagnostics = mutableListOf<String>()
        var writes = 0
        var failWrites = false
        val store = object : Storage {
            override fun read(path: String) = files[path]
            override fun writeAtomic(path: String, text: String) {
                if (failWrites) error("disk unavailable")
                writes++
                files[path] = text
            }
        }
        val core = CoreService("cache", storage = store, clock = { 1_000L }, logger = Logger { _, context, message -> diagnostics += "$context: $message" })
        val source = SearchResult("A", 1, "work")
        try {
            core.history.recordPlayback("work", "A", "0", "one", source, 0)
            core.history.recordPlayback("work", "A", "0", "one", source, 0)
            assertEquals(1, writes)
            core.history.recordPlaybackPosition("work", "A", "0", "one", 1234, sourceKey = source.resourceId.key, index = 0)
            core.history.recordPlaybackPosition("work", "A", "0", "one", 1234, sourceKey = source.resourceId.key, index = 0)
            assertEquals(2, writes)
            val beforeFailure = files.toMap()
            failWrites = true
            core.history.recordPlaybackPosition("work", "A", "0", "one", 2345, sourceKey = source.resourceId.key, index = 0)
            assertEquals(beforeFailure, files)
            assertTrue(diagnostics.single().contains("disk unavailable"))
            failWrites = false
            core.history.recordPlaybackPosition("work", "A", "0", "one", 2345, sourceKey = source.resourceId.key, index = 0)
            assertEquals(3, writes)
            assertTrue(files.getValue("cache/last-played-sources.json").contains("2345"))
        } finally { core.close() }
    }

    @Test fun resumeRequiresTheRecordedLineAndExactEpisodeName() {
        val line = PlaybackSource("0", "主线", listOf(EpisodeLink("第一集", "one"), EpisodeLink("第二集", "two")))
        assertEquals(1, line.resumeEpisodeIndex(PlaybackBookmark("0", "第二集", 1)))
        assertEquals(0, line.resumeEpisodeIndex(PlaybackBookmark("2", "第二集", 1)))
        assertEquals(0, line.resumeEpisodeIndex(PlaybackBookmark("0", "02", 1)))
        assertEquals(0, line.resumeEpisodeIndex(null))
    }

    @Test fun lineNamesStayAlignedAcrossEmptyAndMalformedGroups() {
        val raw = "第1集${'$'}https://a.test/1?token=a+b#第2集${'$'}https://a.test/2${'$'}${'$'}${'$'}${'$'}${'$'}${'$'}损坏#空${'$'}#正片${'$'}https://b.test/movie"
        val sources = parsePlaybackSources(raw, "主线${'$'}${'$'}${'$'}空线${'$'}${'$'}${'$'}备用")
        assertEquals(listOf("0", "2"), sources.map { it.id })
        assertEquals(listOf("主线", "备用"), sources.map { it.name })
        assertEquals(2, sources[0].episodes.size)
        assertEquals("https://a.test/1?token=a+b", sources[0].episodes.first().url)
        assertEquals("正片", sources[1].episodes.single().name)
        assertEquals("线路 1", parsePlaybackSources("一${'$'}u", "").single().name)
    }

    @Test fun fullSearchFollowsPaginationAndDetailRetainsMetadata() = runTest {
        val store = MemoryStorage().apply { files["source"] = """{"api_site":{"a":{"name":"🎬一","api":"https://a.test/api?ac=list"}}}""" }
        val requests = mutableListOf<String>()
        val core = CoreService("cache", "source", store, configureClient(HttpClient(testEngine { request ->
            requests += request.url.toString()
            assertEquals(listOf("detail"), request.url.parameters.getAll("ac"))
            if (request.url.parameters["ids"] != null) {
                respond("""{"code":"1","list":[{"vod_id":42,"vod_name":"逐玉","vod_year":"2026","vod_actor":"主演","vod_content":"<p>故事&amp;人物</p>","vod_play_from":"主线${'$'}${'$'}${'$'}备用","vod_play_url":"一${'$'}https://a.test/1${'$'}${'$'}${'$'}一${'$'}https://b.test/1"}]}""")
            } else {
                val page = request.url.parameters["pg"]!!.toInt()
                assertEquals("100", request.url.parameters["pagesize"])
                assertEquals("逐玉", request.url.parameters["wd"])
                val id = if (page == 3) 2 else 1
                respond("""{"code":1,"pagecount":"3","list":[{"vod_id":$id,"vod_name":"逐玉","vod_year":2026,"type_name":"国产剧"}]}""")
            }
        })))
        try {
            val response = core.catalog.search("逐玉")
            assertEquals(2, response.works.sumOf { it.sources.size })
            assertEquals(2, response.works.single().sources.size)
            val detail = core.catalog.fetch("🎬一", 42)
            assertEquals("2026", detail.vodYear)
            assertEquals("主演", detail.vodActor)
            assertEquals("故事&人物", detail.vodContent)
            assertEquals(listOf("主线", "备用"), detail.playSources.map { it.name })
            assertEquals(2, detail.playSources.sumOf { it.episodes.size })
            val json = wireJson.encodeToString(detail)
            assertFalse("vod_play_url" in json)
            assertFalse("vod_down_url" in json)
            assertEquals(4, requests.size)
        } finally { core.close() }
    }

    @Test fun errorsAndProxyQueryParametersRespectProvideContract() {
        assertFails { parseVodList("""{"code":1001,"msg":"失败","list":[]}""") }
        assertEquals(1, parseVodList("""{"code":"1","list":[{"vod_id":1}]}""").size)
        val url = apiUrl("https://proxy.test/?url=https%3A%2F%2Fa.test%2Fapi%3Fac%3Dlist&token=keep", mapOf("ac" to "detail", "ids" to "42"))
        val outer = io.ktor.http.Url(url)
        assertEquals("keep", outer.parameters["token"])
        val inner = io.ktor.http.Url(outer.parameters["url"]!!)
        assertEquals(listOf("detail"), inner.parameters.getAll("ac"))
        assertEquals("42", inner.parameters["ids"])
    }
}
