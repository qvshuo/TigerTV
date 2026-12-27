package art.anjing.tigertv.core

import kotlin.test.Test
import kotlin.test.assertEquals

class SourceHealthTrackerTest {
    @Test
    fun coolsDownAfterThresholdRecoversOnSuccessAndDecaysAfterTtl() {
        var now = 1_000L
        val tracker = SourceHealthTracker { now }
        fun ordered() = tracker.orderCandidates(listOf("a", "b", "good")) { it }
        tracker.recordFailure("a")
        tracker.recordFailure("b")
        assertEquals(listOf("good", "a", "b"), ordered())
        tracker.recordFailure("a")
        assertEquals(listOf("good", "b", "a"), ordered())
        now += productDefaults.sourceCooldownMs + 1
        assertEquals(listOf("good", "a", "b"), ordered())
        tracker.recordSuccess("a")
        assertEquals(listOf("a", "good", "b"), ordered())
        now += productDefaults.sourceHealthTtlMs + 1
        assertEquals(listOf("a", "b", "good"), ordered())
    }
}
