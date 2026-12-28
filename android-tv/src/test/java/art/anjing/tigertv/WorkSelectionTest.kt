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
            VideoWork(id, group.first().vodName, group, group.first().resourceId.key)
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
        viewModel.detail.selectResult(a)
        advanceUntilIdle()
        assertEquals(listOf(backup), viewModel.detail.episodes)
        viewModel.detail.openRecentPlayback(RecentPlayback("played", a, PlaybackBookmark("0", page.name, 0), emptyMap(), 0, 1))
        advanceUntilIdle()
        assertEquals(listOf(page), viewModel.detail.episodes)
        assertEquals(0, viewModel.detail.takeExactRecentEpisode())
    }

    @Test fun recentCardResumesOnlyItsExactResourceLineAndEpisode() = runTest(dispatcher) {
        val recent = RecentPlayback("played", b, PlaybackBookmark("0", second.name, 1), mapOf("0" to mapOf(episodePositionKey(second.name, 1) to 84_000L)), 12, 1)
        viewModel.detail.openRecentPlayback(recent)
        advanceUntilIdle()
        assertEquals(b, viewModel.detail.selectedResult)
        assertEquals(emptyList<VideoWork>(), viewModel.works)
        assertEquals(1, viewModel.detail.takeExactRecentEpisode())
        viewModel.detail.selectEpisode(1)
        assertEquals(84_000L, viewModel.detail.playback.current?.positionMillis)
        assertNull(viewModel.detail.takeExactRecentEpisode())

        viewModel.detail.leaveDetail()
        viewModel.detail.openRecentPlayback(recent.copy(bookmark = PlaybackBookmark("removed", second.name, 1)))
        advanceUntilIdle()
        assertNull(viewModel.detail.takeExactRecentEpisode())
        assertNull(viewModel.detail.playback.current?.url)
        assertEquals(listOf(first, second), viewModel.detail.episodes)

        viewModel.detail.leaveDetail()
        onDetail = { _, id ->
            respond(detailPayload(id, playFrom = "主线", playUrl = "${second.name}\$${second.url}#${second.name}\$${second.url}"))
        }
        viewModel.detail.openRecentPlayback(recent)
        advanceUntilIdle()
        assertEquals(1, viewModel.detail.takeExactRecentEpisode())
        assertNull(viewModel.detail.playback.current?.url)
    }


    @Test fun playbackFailureTriesTheSameEpisodeOnAnotherLineOnlyOnce() = runTest(dispatcher) {
        var backupUrl = backup.url
        onDetail = { _, id ->
            respond(detailPayload(id, playUrl = "${first.name}\$${first.url}#${second.name}\$${second.url}${emptySep}${second.name}\$$backupUrl"))
        }
        viewModel.detail.openWork(aggregateWorks(listOf(a)).single())
        advanceUntilIdle()
        viewModel.detail.selectEpisode(1)
        val primary = requireNotNull(viewModel.detail.playback.current)
        assertEquals(second.url, primary.url)
        viewModel.detail.playback.failed(primary)
        advanceUntilIdle()
        val alternate = requireNotNull(viewModel.detail.playback.current)
        assertEquals(backup.url, alternate.url)
        assertEquals(second.name, alternate.episode)
        viewModel.detail.playback.failed(alternate)
        advanceUntilIdle()
        assertNotNull(viewModel.detail.playback.errorMessage)
        backupUrl = "https://backup.test/refreshed.m3u8"
        viewModel.detail.playback.retry(alternate)
        advanceUntilIdle()
        val retry = requireNotNull(viewModel.detail.playback.current)
        assertEquals(backupUrl, retry.url)
        viewModel.detail.playback.failed(alternate)
        assertSame(retry, viewModel.detail.playback.current)
        viewModel.detail.playback.failed(retry)
        advanceUntilIdle()
        assertEquals(second.url, viewModel.detail.playback.current?.url)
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
        viewModel.detail.selectResult(a)
        runCurrent()
        viewModel.detail.leaveDetail()
        runCurrent()
        assertTrue(cancelled)
        assertFalse(viewModel.detail.isFetching)
        assertNull(viewModel.detail.fetchResponse)
        shouldBlock = false
        viewModel.detail.selectResult(a)
        advanceUntilIdle()
        assertEquals(first, viewModel.detail.fetchResponse?.playSources?.first()?.episodes?.first())
    }

    @Test fun switchingSitesDiscardsLateDetailAndUsesEachSitesId() = runTest(dispatcher) {
        val delayed = CompletableDeferred<Unit>()
        onDetail = { host, id ->
            if (host == "a.test") delayed.await()
            respond(detailPayload(id))
        }
        viewModel.detail.selectResult(a)
        runCurrent()
        viewModel.detail.selectResult(b)
        advanceUntilIdle()
        delayed.complete(Unit)
        advanceUntilIdle()
        assertEquals("🎬B", viewModel.detail.fetchResponse?.site)
        assertEquals(99, viewModel.detail.fetchResponse?.vodId)
        assertFalse(viewModel.detail.isFetching)
        assertEquals(1, detailCalls["b.test:99"]?.get())
    }

    @Test fun switchingSitesClearsPlaybackAndRetainsGroupedSources() = runTest(dispatcher) {
        viewModel.onKeywordChange("逐玉")
        viewModel.search()
        advanceUntilIdle()
        viewModel.detail.selectResult(a)
        advanceUntilIdle()
        assertEquals(listOf(a, b), viewModel.detail.availableSources)
        viewModel.detail.selectEpisode(0)
        runCurrent()
        viewModel.detail.selectResult(b)
        advanceUntilIdle()
        assertNull(viewModel.detail.playback.current?.url)
        assertEquals(0, viewModel.detail.selectedPlaybackSourceIndex)
        assertEquals(-1, viewModel.detail.playback.selectedEpisodeIndex)
        assertEquals(listOf(a, b), viewModel.detail.availableSources)
    }
}
