package art.anjing.tigertv.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SourceHealthTrackerTest {
    @Test
    fun coolsDownAfterThresholdRecoversOnSuccessAndDecaysAfterTtl() {
        var now = 1_000L
        val tracker = SourceHealthTracker { now }

        tracker.recordFailure("bad")
        assertFalse(tracker.isCoolingDown("bad"))
        tracker.recordFailure("bad")
        assertTrue(tracker.isCoolingDown("bad"))
        assertEquals(listOf("good", "bad"), tracker.orderCandidates(listOf("bad", "good")) { it })

        now += productDefaults.sourceCooldownMs + 1
        assertFalse(tracker.isCoolingDown("bad"))
        assertEquals(listOf("good", "bad"), tracker.orderCandidates(listOf("bad", "good")) { it })

        tracker.recordSuccess("bad", 200)
        assertEquals(listOf("bad", "good"), tracker.orderCandidates(listOf("bad", "good")) { it })

        tracker.recordFailure("a")
        tracker.recordFailure("a")
        tracker.recordFailure("b")
        tracker.recordFailure("b")
        assertEquals(listOf("a", "b"), tracker.orderCandidates(listOf("a", "b")) { it })

        now += productDefaults.sourceHealthTtlMs + 1
        assertFalse(tracker.isCoolingDown("a"))
        assertEquals(listOf("a", "b"), tracker.orderCandidates(listOf("a", "b")) { it })
    }
}
