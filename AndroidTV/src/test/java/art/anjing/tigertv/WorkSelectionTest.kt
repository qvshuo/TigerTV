package art.anjing.tigertv

import androidx.lifecycle.ViewModelStore
import art.anjing.tigertv.core.*
import art.anjing.tigertv.domain.*
import art.anjing.tigertv.ui.viewmodel.TigerTVViewModel
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class WorkSelectionTest {
    private val dispatcher = StandardTestDispatcher()
    private val store = ViewModelStore()
    private val files = ConcurrentHashMap<String, String>()
    private lateinit var storage: Storage
    private lateinit var http: HttpClient
    private lateinit var core: CoreService
    private lateinit var viewModel: TigerTVViewModel

    private val a = SearchResult("🎬A", 1, "逐玉", vodYear = "2026", typeName = "国产剧", siteKey = "a")
    private val b = a.copy(site = "🎬B", vodId = 99, siteKey = "b")
    private val first = EpisodeLink("第一集", "https://a.test/1.m3u8")
    private val second = EpisodeLink("第二集", "https://a.test/2.m3u8")
    private val backup = EpisodeLink("正片", "https://backup.test/1.m3u8")

    private lateinit var onConfig: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData
    private lateinit var onSearch: suspend MockRequestHandleScope.(String, String) -> HttpResponseData
    private lateinit var onDetail: suspend MockRequestHandleScope.(String, Int) -> HttpResponseData
    private lateinit var onHot: suspend MockRequestHandleScope.(String) -> HttpResponseData
    private val detailCalls = ConcurrentHashMap<String, AtomicInteger>()

    private fun defaultConfigJson() =
        """{"api_site":{"a":{"name":"🎬A","api":"https://a.test/api"},"b":{"name":"🎬B","api":"https://b.test/api"},"c":{"name":"🎬C","api":"https://c.test/api"}}}"""

    private val emptySep = "\$\$\$\$\$\$"

    private fun detailPayload(
        vodId: Int,
        name: String = "逐玉",
        playFrom: String = "主线${emptySep}备用",
        playUrl: String = "${first.name}\$${first.url}#${second.name}\$${second.url}${emptySep}${backup.name}\$${backup.url}",
        pic: String = "",
    ): String =
        """{"code":1,"list":[{"vod_id":$vodId,"vod_name":"$name","vod_year":"2026","type_name":"国产剧","vod_pic":"$pic","vod_play_from":"$playFrom","vod_play_url":"$playUrl"}]}"""

    private fun searchPayload(vararg items: Pair<Int, String>): String {
        val rows = items.joinToString(",") { (id, title) ->
            """{"vod_id":$id,"vod_name":"$title","vod_year":"2026","type_name":"国产剧"}"""
        }
        return """{"code":1,"pagecount":1,"list":[$rows]}"""
    }

    private fun aggregateWorks(results: List<SearchResult>): List<VideoWork> =
        results.groupBy(::workId).map { (id, group) ->
            VideoWork(id, group.first().vodName, group, group.first().coverKey)
        }

    private suspend fun TestScope.flushPersistence() {
        advanceUntilIdle()
        viewModel.awaitPersistence()
        advanceUntilIdle()
    }

    private fun newCore(clockMillis: () -> Long = System::currentTimeMillis): CoreService = CoreService(
        directory = "cache",
        storage = storage,
        client = http,
        clock = clockMillis,
        searchCacheTtlMillis = 0,
        configUrls = listOf("https://config.test/config.json" to 5_000L),
    )

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        files.clear()
        detailCalls.clear()
        storage = object : Storage {
            override fun read(path: String) = files[path]
            override fun writeAtomic(path: String, text: String) { files[path] = text }
        }
        onConfig = { respond(defaultConfigJson()) }
        onSearch = { site, query ->
            if (query == "逐玉") when (site) {
                "a.test" -> respond(searchPayload(1 to "逐玉"))
                "b.test" -> respond(searchPayload(99 to "逐玉"))
                else -> respond("""{"code":1,"pagecount":1,"list":[]}""")
            } else {
                respond("""{"code":1,"pagecount":1,"list":[]}""")
            }
        }
        onDetail = { _, id -> respond(detailPayload(id)) }
        onHot = { """{"total":0,"subject_collection_items":[]}""".let { respond(it) } }

        http = configureClient(HttpClient(MockEngine(MockEngineConfig().apply {
            this.dispatcher = this@WorkSelectionTest.dispatcher
            addHandler { request ->
                val host = request.url.host
                when {
                    host == "config.test" -> onConfig(this, request)
                    host == "m.douban.com" -> onHot(this, request.url.encodedPath)
                    request.url.parameters["wd"] != null -> onSearch(this, host, request.url.parameters["wd"]!!)
                    request.url.parameters["ids"] != null -> {
                        val id = request.url.parameters["ids"]!!.toInt()
                        detailCalls.getOrPut("$host:$id") { AtomicInteger() }.incrementAndGet()
                        onDetail(this, host, id)
                    }
                    else -> respondError(HttpStatusCode.NotFound)
                }
            }
        })))
        core = newCore()
        viewModel = TigerTVViewModel(core, ioDispatcher = dispatcher)
        store.put("player", viewModel)
    }

    @After fun tearDown() {
        try {
            runBlocking { viewModel.awaitPersistence() }
            store.clear()
            dispatcher.scheduler.runCurrent()
            core.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test fun detailPrefersDirectMediaUnlessThereIsAnExactRecentLine() = runTest(dispatcher) {
        val page = first.copy(url = "https://a.test/watch/1")
        onDetail = { host, id ->
            if (host == "a.test") respond(detailPayload(id, playFrom = "页面${emptySep}直连", playUrl = "${page.name}\$${page.url}${emptySep}${backup.name}\$${backup.url}"))
            else respond(detailPayload(id))
        }
        viewModel.selectResult(a)
        advanceUntilIdle()
        assertEquals(listOf(backup), viewModel.episodes)
        viewModel.openRecentPlayback(RecentPlayback("played", a, PlaybackBookmark("0", page.name, 0), emptyMap(), 0, 1))
        advanceUntilIdle()
        assertEquals(listOf(page), viewModel.episodes)
        assertEquals(0, viewModel.takeExactRecentEpisode())
    }

    @Test fun recentCardResumesOnlyItsExactResourceLineAndEpisode() = runTest(dispatcher) {
        val recent = RecentPlayback("played", b, PlaybackBookmark("0", second.name, 1), mapOf("0" to mapOf(episodePositionKey(second.name, 1) to 84_000L)), 12, 1)
        viewModel.openRecentPlayback(recent)
        advanceUntilIdle()
        assertEquals(b, viewModel.selectedResult)
        assertEquals(emptyList<VideoWork>(), viewModel.works)
        assertEquals(1, viewModel.takeExactRecentEpisode())
        viewModel.selectEpisode(1)
        assertEquals(84_000L, viewModel.playbackSession?.positionMillis)
        assertNull(viewModel.takeExactRecentEpisode())

        viewModel.leaveDetail()
        viewModel.openRecentPlayback(recent.copy(bookmark = PlaybackBookmark("removed", second.name, 1)))
        advanceUntilIdle()
        assertNull(viewModel.takeExactRecentEpisode())
        assertNull(viewModel.playbackSession?.url)
        assertEquals(listOf(first, second), viewModel.episodes)

        viewModel.leaveDetail()
        onDetail = { _, id ->
            respond(detailPayload(id, playFrom = "主线", playUrl = "${second.name}\$${second.url}#${second.name}\$${second.url}"))
        }
        viewModel.openRecentPlayback(recent)
        advanceUntilIdle()
        assertEquals(1, viewModel.takeExactRecentEpisode())
        assertNull(viewModel.playbackSession?.url)
    }

    @Test fun recentPlaybackKeepsMatchingSourcesWhenOriginalFails() = runTest(dispatcher) {
        viewModel.onKeywordChange("逐玉")
        viewModel.search()
        advanceUntilIdle()
        val work = viewModel.works.single()
        onDetail = { host, id ->
            if (host == "b.test") respondError(HttpStatusCode.InternalServerError)
            else respond(detailPayload(id))
        }
        viewModel.openRecentPlayback(RecentPlayback(work.id, b, PlaybackBookmark("0", second.name, 1), emptyMap(), 0, 1))
        advanceUntilIdle()
        assertEquals(b, viewModel.selectedResult)
        assertEquals(setOf(a, b), viewModel.availableSources.toSet())
        viewModel.selectResult(a)
        advanceUntilIdle()
        assertNull(viewModel.takeExactRecentEpisode())
        assertEquals(listOf(first, second), viewModel.episodes)
    }

    @Test fun supersededConfigFailureCannotReplaceSuccessfulRetry() = runTest(dispatcher) {
        runCurrent()
        files.remove("cache/source-config-cache.json")
        val late = CompletableDeferred<String>()
        var failFirst = true
        onConfig = {
            if (failFirst) {
                failFirst = false
                withContext(NonCancellable) { late.await() }
                respondError(HttpStatusCode.InternalServerError)
            } else {
                respond(defaultConfigJson())
            }
        }
        val retryingCore = newCore(clockMillis = { 10L * CoreService.DAY })
        val vm = TigerTVViewModel(retryingCore, ioDispatcher = dispatcher)
        try {
            runCurrent()
            vm.retryLoadConfig()
            runCurrent()
            late.complete("fail")
            advanceUntilIdle()
            assertNull(vm.configErrorMessage)
        } finally {
            retryingCore.close()
        }
    }

    @Test fun warmupYieldsToTheNewVisibleCategoryAndCancelsOnLeavingHome() = runTest(dispatcher) {
        val warmStarted = mutableListOf<String>()
        val blockWarm = CompletableDeferred<Unit>()
        onHot = { path ->
            when {
                "tv_domestic" in path -> respond("""{"total":1,"subject_collection_items":[{"id":"1","title":"国产甲"}]}""")
                "tv_korean" in path -> {
                    warmStarted += path
                    if (warmStarted.size == 1) {
                        blockWarm.await()
                    }
                    respond("""{"total":1,"subject_collection_items":[{"id":"2","title":"韩剧甲"}]}""")
                }
                else -> respond("""{"total":1,"subject_collection_items":[{"id":"3","title":"其他"}]}""")
            }
        }
        viewModel.loadHotSearchCategories()
        val firstCategory = viewModel.hotSearchCategories[0].id
        val secondCategory = "korean"
        val loadJob = launch { viewModel.loadHotSearches() }
        runCurrent()
        assertEquals(listOf("国产甲"), viewModel.hotSearches.map { it.title })
        assertFalse(viewModel.isLoadingHotSearches)

        viewModel.selectHotSearchCategory(secondCategory)
        loadJob.join()
        val secondJob = launch { viewModel.loadHotSearches() }
        runCurrent()
        assertEquals(listOf("韩剧甲"), viewModel.hotSearches.map { it.title })
        viewModel.cancelHotSearchWarmup()
        blockWarm.complete(Unit)
        secondJob.join()
        assertEquals(firstCategory, viewModel.hotSearchCategories[0].id)
    }

    @Test fun switchingToAPreloadedCategoryShowsItsItemsImmediately() = runTest(dispatcher) {
        onHot = { path ->
            if ("tv_domestic" in path) respond("""{"total":1,"subject_collection_items":[{"id":"1","title":"国产甲"}]}""")
            else respond("""{"total":1,"subject_collection_items":[{"id":"2","title":"预加载韩剧"}]}""")
        }
        viewModel.loadHotSearchCategories()
        viewModel.loadHotSearches()
        advanceUntilIdle()
        val secondCategory = viewModel.hotSearchCategories[1].id
        viewModel.selectHotSearchCategory(secondCategory)
        assertEquals(listOf("预加载韩剧"), viewModel.hotSearches.map { it.title })
        assertFalse(viewModel.isLoadingHotSearches)
    }

    @Test fun changingHotCategoryCancelsOldResultsWithoutWritingHistory() = runTest(dispatcher) {
        val holdChinese = CompletableDeferred<Unit>()
        onHot = { path ->
            if ("tv_domestic" in path) {
                holdChinese.await()
                respond("""{"total":1,"subject_collection_items":[{"id":"1","title":"国产甲"}]}""")
            } else {
                respond("""{"total":1,"subject_collection_items":[{"id":"2","title":"韩剧甲"}]}""")
            }
        }
        viewModel.loadHotSearchCategories()
        val firstCategory = viewModel.hotSearchCategories[0].id
        val secondCategory = viewModel.hotSearchCategories[1].id
        assertEquals(firstCategory, viewModel.selectedHotCategory)
        val old = launch { viewModel.loadHotSearches() }
        runCurrent()
        assertTrue(viewModel.isLoadingHotSearches)
        viewModel.selectHotSearchCategory(secondCategory)
        old.cancelAndJoin()
        viewModel.loadHotSearches()
        assertEquals(listOf("韩剧甲"), viewModel.hotSearches.map { it.title })
        assertFalse(viewModel.isLoadingHotSearches)
        viewModel.selectHotSearchCategory("unknown")
        assertEquals(secondCategory, viewModel.selectedHotCategory)
        assertTrue(core.history.searchHistory().isEmpty())
    }

    @Test fun disposingViewModelLeavesPersistenceWithCoreQueue() = runTest(dispatcher) {
        viewModel.onKeywordChange("逐玉")
        viewModel.search()
        advanceUntilIdle()
        viewModel.selectResult(a)
        advanceUntilIdle()
        viewModel.selectEpisode(0)
        advanceUntilIdle()
        val session = requireNotNull(viewModel.playbackSession)
        viewModel.playbackDidStart(session)
        viewModel.savePlaybackPosition(session, 123_000)
        store.clear()
        flushPersistence()
        assertEquals(123_000L, core.history.snapshot().work(session.workId)?.positions?.get(session.sourceKey)?.get(session.line)?.get(episodePositionKey(session.episode, session.index)))
    }

    @Test fun progressKeepsItsOriginalIdentityAcrossNavigation() = runTest(dispatcher) {
        viewModel.onKeywordChange("逐玉")
        viewModel.search()
        advanceUntilIdle()
        viewModel.selectResult(a)
        advanceUntilIdle()
        viewModel.selectEpisode(1)
        advanceUntilIdle()
        val original = requireNotNull(viewModel.playbackSession)
        viewModel.playbackDidStart(original)
        viewModel.savePlaybackPosition(original, 754_000)
        viewModel.selectEpisode(1)
        advanceUntilIdle()
        assertEquals(754_000L, viewModel.playbackSession?.positionMillis)
        viewModel.selectResult(b)
        advanceUntilIdle()
        viewModel.selectEpisode(1)
        advanceUntilIdle()
        assertEquals(0L, viewModel.playbackSession?.positionMillis)
        viewModel.savePlaybackPosition(original, 755_000)
        viewModel.playbackDidStart(original)
        flushPersistence()
        val savedWork = core.history.snapshot().work(viewModel.works.single().id)
        assertEquals(754_000L, savedWork?.positions?.get(original.sourceKey)?.get("0")?.get(episodePositionKey(second.name, 1)))
        assertNull(savedWork?.positions?.get(b.coverKey))
        viewModel.selectResult(a)
        advanceUntilIdle()
        viewModel.selectEpisode(0)
        advanceUntilIdle()
        assertEquals(0L, viewModel.playbackSession?.positionMillis)
        viewModel.selectEpisode(1)
        advanceUntilIdle()
        assertEquals(754_000L, viewModel.playbackSession?.positionMillis)
        val current = requireNotNull(viewModel.playbackSession)
        viewModel.playbackDidStart(current)
        assertTrue(viewModel.playbackDidEnd(current))
        assertFalse(viewModel.playbackDidEnd(current))
        flushPersistence()
        viewModel.clearPlayback()
        viewModel.selectEpisode(1)
        advanceUntilIdle()
        assertEquals(0L, viewModel.playbackSession?.positionMillis)
    }

    @Test fun onlyActualPlaybackUpdatesTheSelectedResourcesBookmark() = runTest(dispatcher) {
        viewModel.onKeywordChange("逐玉")
        viewModel.search()
        advanceUntilIdle()
        val work = viewModel.works.single()
        viewModel.selectResult(b)
        flushPersistence()
        assertNull(core.history.snapshot().work(work.id))
        viewModel.selectEpisode(0)
        flushPersistence()
        viewModel.playbackDidStart(requireNotNull(viewModel.playbackSession).copy())
        flushPersistence()
        assertNull(core.history.snapshot().work(work.id))
        viewModel.playbackDidStart(requireNotNull(viewModel.playbackSession))
        flushPersistence()
        assertEquals(b, viewModel.viewingHistory?.preferredSource(viewModel.works.single()))
        assertEquals("🎬B", core.history.snapshot().work(work.id)?.site)
        viewModel.selectResult(a)
        advanceUntilIdle()
        viewModel.selectEpisode(0)
        advanceUntilIdle()
        viewModel.playbackDidStart(requireNotNull(viewModel.playbackSession))
        flushPersistence()
        assertEquals(a.site, viewModel.viewingHistory?.work(viewModel.works.single().id)?.site)
    }

    @Test fun lateSearchSnapshotsKeepLocalProgressAndStillMergeNewResources() = runTest(dispatcher) {
        val holdB = CompletableDeferred<Unit>()
        onSearch = { site, _ ->
            if (site == "b.test") holdB.await()
            respond(if (site == "a.test") searchPayload(1 to "逐玉") else if (site == "b.test") searchPayload(99 to "逐玉") else """{"code":1,"pagecount":1,"list":[]}""")
        }
        viewModel.onKeywordChange("逐玉")
        viewModel.search()
        runCurrent()
        viewModel.selectResult(a)
        runCurrent()
        viewModel.selectEpisode(1)
        runCurrent()
        val session = requireNotNull(viewModel.playbackSession)
        viewModel.playbackDidStart(session)
        viewModel.savePlaybackPosition(session, 123_000)
        holdB.complete(Unit)
        flushPersistence()
        val work = viewModel.works.single()
        assertEquals(listOf(a, b), work.sources)
        assertEquals("🎬A", viewModel.viewingHistory?.work(work.id)?.site)
        assertEquals(PlaybackBookmark("0", second.name, 1), viewModel.viewingHistory?.bookmark(work.id, a))
        assertEquals(123_000L, viewModel.viewingHistory?.position(work.id, a, PlaybackSource("0", "主线", listOf(first, second)), 1))
    }

    @Test fun partialSearchIsVisibleWhileOtherSitesAreStillLoading() = runTest(dispatcher) {
        val holdA = CompletableDeferred<Unit>()
        onSearch = { site, _ ->
            if (site == "a.test") holdA.await()
            respond(if (site == "a.test") searchPayload(1 to "逐玉") else if (site == "b.test") searchPayload(99 to "逐玉") else """{"code":1,"pagecount":1,"list":[]}""")
        }
        viewModel.onKeywordChange("逐玉")
        viewModel.search()
        runCurrent()
        assertTrue(viewModel.isSearching)
        assertEquals(listOf(b), viewModel.works.single().sources)
        holdA.complete(Unit)
        advanceUntilIdle()
        assertFalse(viewModel.isSearching)
        assertEquals(listOf(a, b), viewModel.works.single().sources)
    }

    @Test fun coverRequestsShareThreePermitsAndStopAtTheFirstValidSource() = runTest(dispatcher) {
        onSearch = { site, _ ->
            when (site) {
                "a.test" -> respond(searchPayload(1 to "逐玉", 2 to "作品2", 3 to "作品3", 4 to "作品4", 5 to "作品5"))
                "b.test" -> respond(searchPayload(99 to "逐玉"))
                "c.test" -> respond(searchPayload(100 to "逐玉"))
                else -> respond("""{"code":1,"pagecount":1,"list":[]}""")
            }
        }
        val calls = mutableListOf<Pair<String, Int>>()
        val release = CompletableDeferred<Unit>()
        onDetail = { host, id ->
            calls += host to id
            release.await()
            val pic = if (host == "a.test" && id == 1) "invalid" else "https://cover.test/$id.jpg"
            respond(detailPayload(id, pic = pic))
        }
        viewModel.onKeywordChange("逐玉")
        viewModel.search()
        advanceUntilIdle()
        viewModel.works.forEach(viewModel::loadCoverFallbackIfPossible)
        runCurrent()
        assertEquals(3, calls.size)
        assertFalse(calls.any { it.first == "b.test" })
        release.complete(Unit)
        advanceUntilIdle()
        assertEquals(6, calls.size)
        assertFalse(calls.any { it.first == "c.test" })
        assertEquals("https://cover.test/99.jpg", viewModel.coverFallbacks[b.coverKey])
    }

    @Test fun newSearchCancelsVisibleCoverRequests() = runTest(dispatcher) {
        var cancelled = false
        onDetail = { _, _ ->
            try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        }
        viewModel.onKeywordChange("逐玉")
        viewModel.search()
        runCurrent()
        viewModel.loadCoverFallbackIfPossible(viewModel.works.single())
        runCurrent()
        viewModel.onKeywordChange("另一部")
        viewModel.search()
        advanceUntilIdle()
        assertTrue(cancelled)
        assertTrue(viewModel.coverFallbacks.isEmpty())
    }

    @Test fun historyChangesReachCoreStoreInUserOrder() = runTest(dispatcher) {
        runCurrent()
        viewModel.onKeywordChange("逐玉")
        viewModel.search()
        viewModel.clearHistory()
        flushPersistence()
        assertTrue(viewModel.searchHistory.isEmpty())
        assertTrue(core.history.searchHistory().isEmpty())
    }

    @Test fun leavingResultsCancelsSearchAndClearsState() = runTest(dispatcher) {
        val holdB = CompletableDeferred<Unit>()
        var cancelled = false
        onSearch = { site, _ ->
            if (site == "b.test") try {
                holdB.await()
            } finally {
                cancelled = true
            }
            respond(if (site == "a.test") searchPayload(1 to "逐玉") else """{"code":1,"pagecount":1,"list":[]}""")
        }
        viewModel.onKeywordChange("逐玉")
        viewModel.search()
        runCurrent()
        assertFalse(viewModel.works.isEmpty())
        viewModel.clearResults()
        runCurrent()
        assertTrue(cancelled)
        assertTrue(viewModel.works.isEmpty())
        assertFalse(viewModel.isSearching)
    }

    @Test fun heroPlayResumesLastActuallyPlayedEpisodeAndRestoresLine() = runTest(dispatcher) {
        viewModel.onKeywordChange("逐玉")
        viewModel.search()
        advanceUntilIdle()
        viewModel.selectResult(b)
        advanceUntilIdle()
        viewModel.selectEpisode(1)
        advanceUntilIdle()
        viewModel.playbackDidStart(requireNotNull(viewModel.playbackSession))
        flushPersistence()
        viewModel.selectResult(a)
        advanceUntilIdle()
        viewModel.selectResult(b)
        advanceUntilIdle()
        assertEquals(1, viewModel.resumeEpisodeIndex)
        viewModel.selectPlaybackSource(1)
        viewModel.selectEpisode(0)
        advanceUntilIdle()
        viewModel.playbackDidStart(requireNotNull(viewModel.playbackSession))
        flushPersistence()
        viewModel.selectResult(a)
        advanceUntilIdle()
        viewModel.selectResult(b)
        advanceUntilIdle()
        assertEquals(1, viewModel.selectedPlaybackSourceIndex)
        assertEquals(0, viewModel.resumeEpisodeIndex)
        assertEquals(backup, viewModel.episodes[viewModel.resumeEpisodeIndex])
    }

    @Test fun resourcesRestoreTheirOwnEpisodeNamesAndLines() = runTest(dispatcher) {
        val bFirst = EpisodeLink("01", "https://b.test/1.m3u8")
        val bSecond = EpisodeLink("02", "https://b.test/2.m3u8")
        onDetail = { host, id ->
            if (host == "b.test") respond(detailPayload(id, playFrom = "B线路", playUrl = "${bFirst.name}\$${bFirst.url}#${bSecond.name}\$${bSecond.url}"))
            else respond(detailPayload(id))
        }
        viewModel.onKeywordChange("逐玉")
        viewModel.search()
        advanceUntilIdle()
        viewModel.selectResult(a)
        advanceUntilIdle()
        viewModel.selectEpisode(1)
        advanceUntilIdle()
        viewModel.playbackDidStart(requireNotNull(viewModel.playbackSession))
        flushPersistence()
        viewModel.selectResult(b)
        advanceUntilIdle()
        assertEquals(0, viewModel.resumeEpisodeIndex)
        viewModel.selectEpisode(1)
        advanceUntilIdle()
        viewModel.playbackDidStart(requireNotNull(viewModel.playbackSession))
        flushPersistence()
        viewModel.selectResult(a)
        advanceUntilIdle()
        assertEquals(1, viewModel.resumeEpisodeIndex)
        assertEquals(second.name, viewModel.episodes[viewModel.resumeEpisodeIndex].name)
        viewModel.selectPlaybackSource(1)
        assertEquals(0, viewModel.resumeEpisodeIndex)
        viewModel.selectResult(b)
        advanceUntilIdle()
        assertEquals(1, viewModel.resumeEpisodeIndex)
        assertEquals(bSecond.name, viewModel.episodes[viewModel.resumeEpisodeIndex].name)
        assertEquals(mapOf(a.coverKey to PlaybackBookmark("0", second.name, 1), b.coverKey to PlaybackBookmark("0", bSecond.name, 1)),
            viewModel.viewingHistory?.work(viewModel.works.single().id)?.resources)
    }

    @Test fun unavailableBookmarksFallBackWithoutBorrowingAnotherLinesEpisode() = runTest(dispatcher) {
        val work = aggregateWorks(listOf(a, b)).single()
        core.history.recordPlayback(work.id, a.site, "removed", second.name, a, index = 1)
        viewModel.onKeywordChange("逐玉")
        viewModel.search()
        advanceUntilIdle()
        viewModel.selectResult(a)
        advanceUntilIdle()
        assertEquals(0, viewModel.selectedPlaybackSourceIndex)
        assertEquals(0, viewModel.resumeEpisodeIndex)
        viewModel.selectResult(b)
        advanceUntilIdle()
        assertNull(viewModel.playbackBookmark)
        assertEquals(0, viewModel.resumeEpisodeIndex)
    }

    @Test fun replayingAnOlderResourceUpdatesTheWorksLastSite() = runTest(dispatcher) {
        val work = aggregateWorks(listOf(a, b)).single()
        core.history.recordPlayback(work.id, b.site, "0", second.name, b, index = 1)
        viewModel.onKeywordChange("逐玉")
        viewModel.search()
        advanceUntilIdle()
        viewModel.selectResult(a)
        advanceUntilIdle()
        viewModel.selectEpisode(0)
        advanceUntilIdle()
        viewModel.playbackDidStart(requireNotNull(viewModel.playbackSession))
        flushPersistence()
        assertEquals("🎬A", viewModel.viewingHistory?.work(viewModel.works.single().id)?.site)
        assertEquals(PlaybackBookmark("0", second.name, 1), viewModel.viewingHistory?.bookmark(viewModel.works.single().id, b))
    }

    @Test fun aNewWorkUsesARecentlyPlayedSiteThatIsAvailable() = runTest(dispatcher) {
        val otherA = a.copy(vodId = 10, vodName = "另一部剧", vodPic = "https://a.test/cover.jpg", typeName = "")
        val otherB = b.copy(vodId = 20, vodName = "另一部剧")
        onSearch = { site, _ ->
            when (site) {
                "a.test" -> respond("""{"code":1,"pagecount":1,"list":[{"vod_id":1,"vod_name":"逐玉","vod_year":"2026"},{"vod_id":10,"vod_name":"另一部剧","vod_year":"2026","vod_pic":"https://a.test/cover.jpg"}]}""")
                "b.test" -> respond("""{"code":1,"pagecount":1,"list":[{"vod_id":99,"vod_name":"逐玉","vod_year":"2026"},{"vod_id":20,"vod_name":"另一部剧","vod_year":"2026"}]}""")
                else -> respond("""{"code":1,"pagecount":1,"list":[]}""")
            }
        }
        viewModel.onKeywordChange("剧")
        viewModel.search()
        advanceUntilIdle()
        viewModel.selectResult(b)
        advanceUntilIdle()
        viewModel.selectEpisode(0)
        advanceUntilIdle()
        viewModel.playbackDidStart(requireNotNull(viewModel.playbackSession))
        flushPersistence()
        val unwatched = viewModel.works.first { it.title == "另一部剧" }
        assertNull(viewModel.viewingHistory?.work(unwatched.id)?.site)
        assertEquals("🎬B", viewModel.viewingHistory?.preferredSource(unwatched)?.site)
        assertEquals(otherA, unwatched.orderedSources.first { it.vodPic.isNotBlank() })
        assertEquals(otherB.vodId, unwatched.orderedSources.last().vodId)
    }

    @Test fun rawPlaybackSelectionNeverCallsCatalog() = runTest(dispatcher) {
        val raw = listOf(
            EpisodeLink("HLS", "https://media.test/中文/index.m3u8?sign=a%2Fb%2Bc%3D&literal=a+b"),
            EpisodeLink("MP4", "https://media.test/video.mp4?sign=a%2Fb"),
            EpisodeLink("HTML", "https://page.test/player?id=42&sign=a%2Fb%2Bc%3D"),
        )
        onDetail = { _, id ->
            respond(detailPayload(id, playFrom = "原始地址", playUrl = raw.joinToString("#") { "${it.name}\$${it.url}" }))
        }
        viewModel.openWork(aggregateWorks(listOf(a)).single())
        advanceUntilIdle()
        val callsBefore = detailCalls.values.sumOf { it.get() }
        raw.forEachIndexed { index, episode ->
            viewModel.selectEpisode(index)
            assertEquals(episode.url, viewModel.playbackSession?.url)
            assertEquals(index, viewModel.selectedEpisodeIndex)
            assertEquals(a, viewModel.selectedResult)
            assertEquals(0, viewModel.selectedPlaybackSourceIndex)
            assertNull(viewModel.playbackErrorMessage)
        }
        advanceUntilIdle()
        assertEquals(callsBefore, detailCalls.values.sumOf { it.get() })
    }

    @Test fun cancelledSearchCannotPublishAnIncrementalSnapshotFromDetachedWork() = runTest(dispatcher) {
        onSearch = { site, query ->
            if (query == "old") {
                delay(100)
                respond(if (site == "a.test") searchPayload(1 to "old") else """{"code":1,"pagecount":1,"list":[]}""")
            } else {
                respond(if (site == "a.test") searchPayload(1 to "逐玉") else """{"code":1,"pagecount":1,"list":[]}""")
            }
        }
        viewModel.onKeywordChange("old")
        viewModel.search()
        runCurrent()
        viewModel.onKeywordChange("new")
        viewModel.search()
        advanceUntilIdle()
        assertEquals("逐玉", viewModel.works.single().title)
        assertFalse(viewModel.isSearching)
    }

    @Test fun resourceSwitchSharesAPreloadAndReusesCachedDetails() = runTest(dispatcher) {
        val response = CompletableDeferred<Unit>()
        onDetail = { host, id ->
            if (host == "b.test") response.await()
            respond(detailPayload(id))
        }
        viewModel.selectResult(a)
        runCurrent()
        val preload = launch { viewModel.preloadDetails(listOf(a, b)) }
        runCurrent()
        assertTrue(viewModel.isDetailLoading(b))
        viewModel.selectResult(b)
        runCurrent()
        response.complete(Unit)
        preload.join()
        runCurrent()
        assertEquals("🎬B", viewModel.fetchResponse?.site)
        assertFalse(viewModel.isDetailLoading(b))
        viewModel.selectResult(a)
        assertEquals("🎬A", viewModel.fetchResponse?.site)
        viewModel.selectResult(b)
        assertEquals("🎬B", viewModel.fetchResponse?.site)
        assertEquals(1, detailCalls["a.test:1"]?.get())
        assertEquals(1, detailCalls["b.test:99"]?.get())
    }

    @Test fun lateFailureCannotOverwriteCurrentDetailOrSearch() = runTest(dispatcher) {
        onDetail = { host, id ->
            if (host == "a.test") {
                delay(100)
                respondError(HttpStatusCode.InternalServerError)
            } else {
                respond(detailPayload(id))
            }
        }
        viewModel.selectResult(a)
        runCurrent()
        viewModel.selectResult(b)
        advanceUntilIdle()
        assertEquals("🎬B", viewModel.fetchResponse?.site)
        assertNull(viewModel.fetchErrorMessage)

        onSearch = { site, query ->
            if (query == "old") {
                delay(100)
                respondError(HttpStatusCode.InternalServerError)
            } else {
                respond(if (site == "a.test") searchPayload(1 to "逐玉") else """{"code":1,"pagecount":1,"list":[]}""")
            }
        }
        viewModel.onKeywordChange("old")
        viewModel.search()
        runCurrent()
        viewModel.onKeywordChange("new")
        viewModel.search()
        advanceUntilIdle()
        assertFalse(viewModel.works.isEmpty())
        assertNull(viewModel.searchErrorMessage)
        assertFalse(viewModel.isSearching)
    }

    @Test fun switchingLinesUsesOnlyThatLinesEpisodesAndClearsPlayback() = runTest(dispatcher) {
        viewModel.openWork(aggregateWorks(listOf(a)).single())
        advanceUntilIdle()
        assertEquals(listOf(first, second), viewModel.episodes)
        viewModel.selectEpisode(1)
        advanceUntilIdle()
        assertEquals(second.url, viewModel.playbackSession?.url)
        viewModel.selectPlaybackSource(1)
        assertEquals(listOf(backup), viewModel.episodes)
        assertEquals(-1, viewModel.selectedEpisodeIndex)
        assertNull(viewModel.playbackSession?.url)
        viewModel.selectEpisode(1)
        assertEquals(-1, viewModel.selectedEpisodeIndex)
    }

    @Test fun leavingDetailCancelsFetchAndAllowsReopeningTheSameSource() = runTest(dispatcher) {
        var cancelled = false
        var shouldBlock = true
        onDetail = { _, id ->
            if (shouldBlock) try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
            respond(detailPayload(id))
        }
        viewModel.selectResult(a)
        runCurrent()
        viewModel.leaveDetail()
        runCurrent()
        assertTrue(cancelled)
        assertFalse(viewModel.isFetching)
        assertNull(viewModel.fetchResponse)
        shouldBlock = false
        viewModel.selectResult(a)
        advanceUntilIdle()
        assertEquals(first, viewModel.fetchResponse?.playSources?.first()?.episodes?.first())
    }

    @Test fun switchingSitesDiscardsLateDetailAndUsesEachSitesId() = runTest(dispatcher) {
        val delayed = CompletableDeferred<Unit>()
        onDetail = { host, id ->
            if (host == "a.test") delayed.await()
            respond(detailPayload(id))
        }
        viewModel.selectResult(a)
        runCurrent()
        viewModel.selectResult(b)
        advanceUntilIdle()
        delayed.complete(Unit)
        advanceUntilIdle()
        assertEquals("🎬B", viewModel.fetchResponse?.site)
        assertEquals(99, viewModel.fetchResponse?.vodId)
        assertFalse(viewModel.isFetching)
        assertEquals(1, detailCalls["b.test:99"]?.get())
    }

    @Test fun switchingSitesClearsPlaybackAndRetainsGroupedSources() = runTest(dispatcher) {
        viewModel.onKeywordChange("逐玉")
        viewModel.search()
        advanceUntilIdle()
        viewModel.selectResult(a)
        advanceUntilIdle()
        assertEquals(listOf(a, b), viewModel.availableSources)
        viewModel.selectEpisode(0)
        runCurrent()
        viewModel.selectResult(b)
        advanceUntilIdle()
        advanceUntilIdle()
        assertNull(viewModel.playbackSession?.url)
        assertEquals(0, viewModel.selectedPlaybackSourceIndex)
        assertEquals(-1, viewModel.selectedEpisodeIndex)
        assertEquals(listOf(a, b), viewModel.availableSources)
    }
}
