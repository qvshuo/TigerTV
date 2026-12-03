package art.anjing.tigertv.core

import kotlin.test.*

class MediaTimelineTest {
    @Test fun realIntervalsAndCollapsedBoundaries() {
        val removed = listOf(MediaInterval(300880, 326640), MediaInterval(2428640, 2454400))
        assertEquals(300879L, videoToEffectiveMs(removed, 300879))
        assertEquals(300880L, videoToEffectiveMs(removed, 310000))
        assertEquals(300880L, videoToEffectiveMs(removed, 326640))
        assertEquals(326640L, effectiveToVideoMs(removed, 300880))
        assertEquals(2402880L, videoToEffectiveMs(removed, 2430000))
        assertEquals(2454400L, effectiveToVideoMs(removed, 2402880))
        assertEquals(2448600L, videoToEffectiveMs(removed, 2500120))
        assertEquals(2500120L, effectiveToVideoMs(removed, 2448600))
    }

    @Test fun mergesOverlappingAndAdjacentIntervals() {
        val merged = mergeMediaIntervals(listOf(MediaInterval(20, 30), MediaInterval(10, 20), MediaInterval(10, 15)))
        assertEquals(listOf(MediaInterval(10, 30)), merged)
        assertEquals(30L, effectiveToVideoMs(merged, 10))
    }

    @Test fun seekAndEndBoundariesRemainOnOriginalTimeline() {
        val merged = mergeMediaIntervals(listOf(MediaInterval(10_000, 20_000), MediaInterval(20_000, 25_000)))
        assertEquals(9_999L, videoToEffectiveMs(merged, 9_999))
        assertEquals(10_000L, videoToEffectiveMs(merged, 10_000))
        assertEquals(10_000L, videoToEffectiveMs(merged, 25_000))
        assertEquals(25_000L, effectiveToVideoMs(merged, 10_000))
        assertEquals(45_000L, videoToEffectiveMs(merged, 60_000))
        assertEquals(60_000L, effectiveToVideoMs(merged, 45_000))
    }
}
