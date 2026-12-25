package art.anjing.tigertv.core

import io.ktor.client.HttpClient
import kotlinx.coroutines.runBlocking
import kotlin.test.*

/** Opt-in integration test against the authorized development server. */
class DanmakuLiveTest {
    @Test fun deployedServerReturnsRealEpisodesAndComments() = runBlocking {
        val base = System.getenv("DANMU_API_URL") ?: return@runBlocking
        val http = configureClient(HttpClient())
        val client = DanmakuClient(Network(http), base)
        try {
            val works = listOf("嫁金钗" to "第1集", "逐玉" to "第1集", "后会友期" to "第20261022期第01期")
            for ((work, label) in works) {
                var matched: DanmakuMatch? = null
                client.autoMatch(work, "2026", label) { matched = it }
                assertNotNull(matched, "No valid rolling comments for $work")
                val count = matched.track.comments.count { it.mode == 1 }
                println("$work ${matched.title.source}: episode=${matched.episode.title}, mode1=$count, durationMs=${matched.track.referenceDurationMs}")
            }
        } finally {
            client.close()
            http.close()
        }
    }
}
