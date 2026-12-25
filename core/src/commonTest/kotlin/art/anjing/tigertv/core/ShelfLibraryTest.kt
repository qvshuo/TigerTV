package art.anjing.tigertv.core

import art.anjing.tigertv.domain.*
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class ShelfLibraryTest {
    @Test fun listAndFetchWithoutCachingMediaUrls() = runTest {
        val store = MemoryStorage()
        val requests = mutableListOf<String>()
        val client = configureClient(HttpClient(testEngine { request ->
            assertEquals(HttpMethod.Get, request.method)
            val path = request.url.encodedPath
            requests += path
            when (path) {
                "/api/library" -> respond("""[{"id":7,"title":"Example","year":"2026","category":"TV Shows","poster":""}]""")
                "/api/library/7" -> respond("""[{"name":"第1集","url":"/api/media/abcd.mkv"},{"name":"第2集","url":"/api/media/ef01.mp4"}]""")
                else -> error(path)
            }
        }))
        try {
            val library = ShelfLibrary(Network(client), store, "cache")
            library.configure(ShelfLibrary.Config("https://example.org"))
            library.refresh()
            library.refresh()
            assertEquals(listOf("/api/library"), requests)
            val source = library.merge(SearchResponse("Example", emptyList())).works.single().displaySource
            val episodes = library.fetch(source.vodId).playSources.single().episodes
            assertEquals(listOf("第1集", "第2集"), episodes.map { it.name })
            assertEquals("https://example.org/api/media/abcd.mkv", episodes.first().url)
            assertFalse(store.files.values.any { "/api/media/" in it })
        } finally {
            client.close()
        }
    }

    @Test fun datedIssuesRequireAnExplicitNumber() {
        assertEquals(1, episodeNumber("第20261022期第01期"))
        assertEquals(2, episodeNumber("20261022第2期"))
        assertNull(episodeNumber("第20261127期"))
        assertNull(episodeNumber("20261022沉浸版第1期"))
        assertNull(episodeNumber("20261029 第3期（上）"))
    }

    @Test fun seasonAliasesAndFallbackMatching() {
        assertEquals("示例 第2季", libraryTitle("示例 第二季"))
        assertEquals("示例 第2季", libraryTitle("示例 Season 02", 2))
        val online = PlaybackSource("a", "a", listOf(EpisodeLink("01", "online1"), EpisodeLink("02", "online2")))
        val match = findFallbackEpisode("第2集", listOf(online))
        assertEquals(1, match?.second)
        assertNull(findFallbackEpisode("第3集", listOf(online)))
        val ambiguous = online.copy(episodes = online.episodes + EpisodeLink("2", "another"))
        assertNull(findFallbackEpisode("第2集", listOf(ambiguous)))
        assertEquals(1, findFallbackEpisode("02", listOf(ambiguous))?.second)
    }
}
