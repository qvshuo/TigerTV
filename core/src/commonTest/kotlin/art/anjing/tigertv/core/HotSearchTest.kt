package art.anjing.tigertv.core

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class HotSearchTest {
    @Test fun hotCardsNormalizeScoresAndMatchSharedFixture() = runTest {
        val core = CoreService("cache", storage = MemoryStorage(), client = configureClient(HttpClient(testEngine {
            respond(contractFixture("douban-hot.sample.json"))
        })))
        try {
            val expected = wireJson.decodeFromString<List<art.anjing.tigertv.domain.HotSearchItem>>(contractFixture("hot-search.sample.json"))
            assertEquals(expected, core.hotSearch.load("chinese"))
        } finally { core.close() }
    }

    @Test fun readsAllRecommendationPagesAndKeepsFirstOccurrence() = runTest {
        val starts = mutableListOf<String>()
        val core = CoreService("cache", storage = MemoryStorage(), client = configureClient(HttpClient(testEngine { request ->
            val start = requireNotNull(request.url.parameters["start"])
            starts += start
            val items = if (start == "0") (1..50).joinToString(",") { """{"id":"$it","title":"剧$it"}""" }
                else """{"id":"50","title":"重复"},{"id":"51","title":"剧51"}"""
            respond("""{"total":52,"subject_collection_items":[$items]}""")
        })))
        try {
            val batches = mutableListOf<Int>()
            val titles = core.hotSearch.load("chinese") { batches += it.size }
            assertEquals(listOf(50), batches)
            assertEquals(listOf("0", "50"), starts)
            assertEquals(51, titles.size)
            assertEquals(listOf("剧50", "剧51"), titles.takeLast(2).map { it.title })
        } finally { core.close() }
    }

    @Test fun missingPostersAndInvalidScoresKeepUsableCards() = runTest {
        val core = CoreService("cache", storage = MemoryStorage(), client = configureClient(HttpClient(testEngine {
            respond("""{"subject_collection_items":[
                {"id":"1","title":" 甲 ","pic":null,"rating":{"value":11,"count":-1}},
                {"id":"2","title":"乙","rating":null},
                {"id":"","title":"丙"}
            ]}""")
        })))
        try {
            val cards = core.hotSearch.load("chinese")
            assertEquals(listOf("甲", "乙"), cards.map { it.title })
            assertTrue(cards.all { it.poster.isEmpty() && it.rating == null && it.ratingCount == 0 })
        } finally { core.close() }
    }

    @Test fun hotTitlesAreCachedAndDoNotRequireSourceConfig() = runTest {
        val store = MemoryStorage()
        var now = 0L
        var requests = 0
        var unavailable = false
        val core = CoreService("cache", storage = store, client = configureClient(HttpClient(testEngine { request ->
            requests++
            assertEquals("m.douban.com", request.url.host)
            assertTrue(request.url.encodedPath.contains("tv_domestic/items"))
            assertEquals(USER_AGENT, request.headers["User-Agent"])
            assertEquals("https://m.douban.com/tv/chinese", request.headers["Referer"])
            if (unavailable) respond("", HttpStatusCode.ServiceUnavailable)
            else respond("""{"subject_collection_items":[{"id":"热门甲","title":" 热门甲 "},{"id":"热门甲","title":"热门甲"},{"id":"","title":""},${(1..15).joinToString(",") { """{"id":"剧$it","title":"剧$it"}""" }}]}""")
        })), clock = { now })
        try {
            val titles = core.hotSearch.load("chinese")
            assertEquals(16, titles.size)
            assertEquals(listOf("热门甲", "剧1"), titles.take(2).map { it.title })
            assertEquals(titles, core.hotSearch.load("chinese"))
            assertEquals(1, requests)
            unavailable = true
            now = 6 * 60 * 60 * 1000L
            assertEquals(titles, core.hotSearch.load("chinese"))
            now = CoreService.DAY
            assertTrue(core.hotSearch.load("chinese").isEmpty())
        } finally { core.close() }
    }

    @Test fun categoriesHaveSeparateCachesAndRejectUnknownIds() = runTest {
        val store = MemoryStorage()
        var requests = 0
        val core = CoreService("cache", storage = store, client = configureClient(HttpClient(testEngine {
            requests++
            respond("""{"subject_collection_items":[{"id":"${it.url.encodedPath}","title":"${it.url.encodedPath}"}]}""")
        })))
        try {
            assertEquals(listOf("国产剧", "综艺", "英美剧", "韩剧", "日剧", "动漫"), core.hotSearch.categories().map { it.name })
            val chinese = core.hotSearch.load("chinese")
            val korean = core.hotSearch.load("korean")
            assertNotEquals(chinese, korean)
            assertEquals(chinese, core.hotSearch.load("chinese"))
            assertEquals(2, requests)
            assertFailsWith<IllegalStateException> { core.hotSearch.load("../unknown") }
            assertEquals(2, requests)
        } finally { core.close() }
    }

    @Test fun warmingSkipsTheLoadedCategoryAndSharesInFlightRequests() = runTest {
        val firstGate = CompletableDeferred<Unit>()
        val backgroundGate = CompletableDeferred<Unit>()
        val requests = mutableListOf<String>()
        val engine = MockEngine(MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler {
                val path = it.url.encodedPath
                requests += path
                if (path.contains("tv_domestic")) firstGate.await() else backgroundGate.await()
                respond("""{"subject_collection_items":[{"id":"$path","title":"$path"}]}""")
            }
        })
        val core = CoreService("cache", storage = MemoryStorage(), client = configureClient(HttpClient(engine)))
        try {
            val visible = async { core.hotSearch.load("chinese") }
            runCurrent()
            assertEquals(1, requests.size)
            firstGate.complete(Unit)
            runCurrent()
            assertTrue(visible.await().isNotEmpty())
            val warming = async { core.hotSearch.warm("chinese") }
            runCurrent()
            assertEquals(2, requests.size)
            val selected = async { core.hotSearch.load("korean") }
            runCurrent()
            assertEquals(3, requests.size)
            backgroundGate.complete(Unit)
            warming.await()
            assertTrue(selected.await().isNotEmpty())
            core.hotSearch.load("japanese")
            assertEquals(6, requests.size)
        } finally { core.close() }
    }

    @Test fun cancellingWarmupKeepsCompletedCategoryAndCancelsBackgroundRequests() = runTest {
        val store = MemoryStorage()
        var started = 0
        var cancelled = 0
        val engine = MockEngine(MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler {
                if (it.url.encodedPath.contains("tv_domestic")) respond("""{"subject_collection_items":[{"id":"首类","title":"首类"}]}""")
                else {
                    started++
                    try { awaitCancellation() } finally { cancelled++ }
                }
            }
        })
        val core = CoreService("cache", storage = store, client = configureClient(HttpClient(engine)))
        try {
            assertTrue(core.hotSearch.load("chinese").isNotEmpty())
            val job = launch { core.hotSearch.warm("chinese") }
            runCurrent()
            assertEquals(1, started)
            job.cancelAndJoin()
            assertEquals(1, cancelled)
            assertTrue(store.files.containsKey("cache/hot-cards-v2-chinese.json"))
            assertFalse(store.files.containsKey("cache/hot-cards-v2-korean.json"))
        } finally { core.close() }
    }

    @Test fun failedHotSearchIsNotCachedAndCancellationPropagates() = runTest {
        val store = MemoryStorage()
        val core = CoreService("cache", storage = store, client = configureClient(HttpClient(testEngine {
            awaitCancellation()
        })))
        try {
            val job = async { core.hotSearch.load("chinese") }
            runCurrent()
            job.cancelAndJoin()
            assertTrue(job.isCancelled)
            assertFalse(store.files.containsKey("cache/hot-cards-v2-chinese.json"))
        } finally { core.close() }
    }

    @Test fun allFailedSitesAreAnErrorButSuccessfulEmptySitesAreNot() = runTest {
        val store = MemoryStorage().apply { files["source"] = """{"api_site":{"a":{"name":"🎬一","api":"https://a.test"}}}""" }
        var failed = true
        val core = CoreService("cache", "source", store, configureClient(HttpClient(testEngine {
            if (failed) respond("", HttpStatusCode.ServiceUnavailable)
            else respond("""{"code":1,"list":[]}""")
        })))
        try {
            assertFailsWith<IllegalStateException> { core.catalog.search("剧") }
            failed = false
            assertTrue(core.catalog.search("剧").works.isEmpty())
        } finally { core.close() }
    }
}
