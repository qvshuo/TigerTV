package art.anjing.tigertv.core

import art.anjing.tigertv.domain.SearchResult
import art.anjing.tigertv.domain.VideoWork
import kotlin.time.Clock

class SourceHealthTracker(
    private val clock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private data class Record(val failures: Int, val updatedAtMs: Long)

    private val records = mutableMapOf<String, Record>()

    private fun current(siteId: String, now: Long): Record? {
        val record = records[siteId] ?: return null
        if (now - record.updatedAtMs > productDefaults.sourceHealthTtlMs) {
            records.remove(siteId)
            return null
        }
        return record
    }

    fun recordSuccess(siteId: String) {
        records.remove(siteId)
    }

    fun recordFailure(siteId: String) {
        if (siteId.isBlank()) return
        val now = clock()
        records[siteId] = Record((current(siteId, now)?.failures ?: 0) + 1, now)
    }

    private fun rank(siteId: String, now: Long): Int {
        val record = current(siteId, now) ?: return 0
        return if (record.failures >= productDefaults.sourceFailureThreshold &&
            now - record.updatedAtMs < productDefaults.sourceCooldownMs) 2 else 1
    }

    fun <T> orderCandidates(candidates: List<T>, siteIdOf: (T) -> String): List<T> {
        val now = clock()
        return candidates.sortedBy { rank(siteIdOf(it), now) }
    }

    internal fun preferred(candidates: List<SearchResult>): SearchResult? {
        val now = clock()
        return candidates.minByOrNull { rank(it.siteId, now) }
    }
}

fun PlaybackHistory?.preferredSource(
    work: VideoWork,
    available: List<SearchResult> = work.sources,
    health: SourceHealthTracker? = null,
): SearchResult {
    available.firstOrNull { it.siteKey == SHELF_SITE }?.let { return it }
    val saved = this?.byWork?.get(work.id)
    val savedSiteKey = saved?.recent?.source?.siteKey
    return available.firstOrNull {
        saved?.sourceKey != null && it.resourceId.key == saved.sourceKey &&
            (savedSiteKey == null || savedSiteKey == it.siteKey)
    } ?: available.firstOrNull {
        if (this?.recentSiteKey != null) it.siteKey == recentSiteKey else !it.ambiguousSiteName && it.site == this?.recentSite
    } ?: health?.preferred(available) ?: available.firstOrNull() ?: work.sources.first()
}
