package art.anjing.tigertv.core

import kotlin.test.*
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class DanmakuClientTest {
    @Test fun reusedDiskSlotWithStaleIndexIsACacheMiss() = runTest {
        val disk = mutableMapOf<String, String>()
        val committed = CompletableDeferred<Unit>()
        val storage = object : Storage {
            override fun read(path: String) = disk[path]
            override fun writeAtomic(path: String, text: String) {
                disk[path] = text
                if (path == "tracks/index.json") committed.complete(Unit)
            }
        }
        val url = "https://example.test/episodes/7"
        val track = DanmakuTrack(null, listOf(DanmakuComment(500L, "第七集", 1, 0)))
        val writer = DanmakuTrackCache(clock = { 1L }, storage = storage, directory = "tracks")
        try {
            writer.cachedOrFetchTrack(url, manual = false, diskChecked = true) { track }
            committed.await()
        } finally {
            writer.close()
        }
        val reader = DanmakuTrackCache(clock = { 1L }, storage = storage, directory = "tracks")
        try {
            val slot = "tracks/slot-0.json"
            val current = wireJson.decodeFromString<JsonObject>(disk.getValue(slot))
            disk[slot] = wireJson.encodeToString(JsonObject(current + ("key" to JsonPrimitive("another-track"))))
            assertNull(reader.peekTrack(url))
        } finally {
            reader.close()
        }
    }

    @Test fun tokenPathAndEpisodeTitlesUseTheUpstreamContract() = runTest {
        val http = configureClient(HttpClient(testEngine { request ->
            assertEquals("/example-token/api/v2/bangumi/42", request.url.encodedPath)
            respond("""{"success":true,"bangumi":{"seasons":[{"id":"two","name":"第二季"}],"episodes":[{"seasonId":"two","episodeId":99,"episodeTitle":"正片","episodeNumber":"2"}]}}""")
        }))
        val client = DanmakuClient(Network(http), "https://example.test/example-token/")
        try {
            val episodes = client.episodes(42)
            assertEquals(DanmakuEpisode(99, "正片", "2", season = 2, seasonId = "two"), episodes.single())
        } finally {
            client.close()
            http.close()
        }
    }

    @Test fun parsesCapturedServiceShapeAndRejectsInvalidTimestamps() {
        val track = parseDanmakuTrack("""{"videoDuration":2888.2,"count":3,"comments":[{"cid":1,"p":"0.00,1,16777215,[youku]","m":"测试弹幕"},{"p":"1.25,5,255,[youku]","m":"第二条"},{"p":"-1,1,0,x","m":"无效"}]}""")
        assertEquals(2_888_200L, track.referenceDurationMs)
        assertEquals(listOf(0L), track.comments.map { it.timeMs })
        assertEquals(0xFFFFFF, track.comments.first().color)
        assertNull(parseDanmakuTrack("""{"videoDuration":0,"comments":[]}""").referenceDurationMs)
    }

    @Test fun recentTrackIsReusedOnlyForTheSameServerAndEpisode() = runTest {
        val requests = mutableListOf<String>()
        var now = 0L
        val http = configureClient(HttpClient(testEngine { request ->
            requests += request.url.encodedPath
            respond("""{"comments":[{"p":"1,1,0","m":"测试"}]}""")
        }))
        val cache = DanmakuTrackCache(clock = { now })
        try {
            val network = Network(http)
            fun client(path: String) = DanmakuClient(network, "https://example.test/$path", cache)
            val first = client("a").comments(7)
            assertSame(first, client("a").comments(7))
            assertNotSame(first, client("b").comments(7))
            assertNotSame(first, client("a").comments(8))
            now = selectionRules.trackTtlMs
            assertNotSame(first, client("a").comments(7))
            assertEquals(listOf("/a/api/v2/comment/7", "/b/api/v2/comment/7", "/a/api/v2/comment/8", "/a/api/v2/comment/7"), requests)
        } finally {
            cache.close()
            http.close()
        }
    }
}
