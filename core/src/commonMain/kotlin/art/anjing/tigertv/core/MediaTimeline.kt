package art.anjing.tigertv.core

data class MediaInterval(val startMs: Long, val endMs: Long) {
    init { require(startMs >= 0 && endMs > startMs) }
}

fun mergeMediaIntervals(intervals: List<MediaInterval>): List<MediaInterval> {
    if (intervals.size <= 1) return intervals
    return intervals.sortedBy { it.startMs }.fold(mutableListOf()) { result, next ->
        val last = result.lastOrNull()
        if (last != null && next.startMs <= last.endMs) {
            result[result.lastIndex] = MediaInterval(last.startMs, maxOf(last.endMs, next.endMs))
        } else result.add(next)
        result
    }
}

fun videoToEffectiveMs(ads: List<MediaInterval>, videoMs: Long): Long {
    require(videoMs >= 0)
    var removed = 0L
    for (ad in ads) {
        if (videoMs < ad.startMs) break
        if (videoMs < ad.endMs) return ad.startMs - removed
        removed += ad.endMs - ad.startMs
    }
    return videoMs - removed
}

fun effectiveToVideoMs(ads: List<MediaInterval>, effectiveMs: Long): Long {
    require(effectiveMs >= 0)
    var result = effectiveMs
    for (ad in ads) {
        if (result < ad.startMs) break
        val length = ad.endMs - ad.startMs
        require(result <= Long.MAX_VALUE - length)
        result += length
    }
    return result
}
