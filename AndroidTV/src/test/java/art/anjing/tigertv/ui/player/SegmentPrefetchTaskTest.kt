package art.anjing.tigertv.ui.player

import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SegmentPrefetchTaskTest {
    @Test fun cancellationReleasesQueuedCapacityAndKeepsRunningCapacityUntilExit() {
        val inFlight = AtomicInteger()
        var executed = 0
        val queued = SegmentPrefetchTask(inFlight) { executed++ }
        assertTrue(queued.cancel(true))
        assertEquals(0, inFlight.get())
        queued.run()
        assertEquals(0, executed)
        assertEquals(0, inFlight.get())

        var occupiedAfterCancel = 0
        lateinit var running: SegmentPrefetchTask
        running = SegmentPrefetchTask(inFlight) {
            running.cancel(false)
            occupiedAfterCancel = inFlight.get()
        }
        running.run()
        assertEquals(1, occupiedAfterCancel)
        assertEquals(0, inFlight.get())
    }
}
