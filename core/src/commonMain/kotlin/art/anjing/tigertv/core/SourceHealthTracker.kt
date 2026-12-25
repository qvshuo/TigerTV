package art.anjing.tigertv.core

import kotlin.math.roundToLong
import kotlin.time.Clock

class SourceHealthTracker(
    private val clock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private data class Record(
        val consecutiveFailures: Int = 0,
        val cooldownUntilMs: Long = 0L,
        val ewmaFirstFrameMs: Long? = null,
        val updatedAtMs: Long = 0L,
    )

    private val records = mutableMapOf<String, Record>()

    private fun current(siteId: String, now: Long): Record? {
        val record = records[siteId] ?: return null
        if (now - record.updatedAtMs > productDefaults.sourceHealthTtlMs) {
            records.remove(siteId)
            return null
        }
        return record
    }

    fun recordSuccess(siteId: String, firstFrameMs: Long? = null) {
        if (siteId.isBlank()) return
        val now = clock()
        val previous = current(siteId, now)
        val validSample = firstFrameMs?.takeIf { it > 0L }
        val ewma = when {
            validSample == null -> previous?.ewmaFirstFrameMs
            previous?.ewmaFirstFrameMs == null -> validSample
            else -> (0.3 * validSample + 0.7 * previous.ewmaFirstFrameMs).roundToLong()
        }
        records[siteId] = Record(
            consecutiveFailures = 0,
            cooldownUntilMs = 0L,
            ewmaFirstFrameMs = ewma,
            updatedAtMs = now,
        )
    }

    fun recordFailure(siteId: String) {
        if (siteId.isBlank()) return
        val now = clock()
        val failures = (current(siteId, now)?.consecutiveFailures ?: 0) + 1
        val cooldownUntil = if (failures >= productDefaults.sourceFailureThreshold) {
            now + productDefaults.sourceCooldownMs
        } else {
            0L
        }
        records[siteId] = Record(
            consecutiveFailures = failures,
            cooldownUntilMs = cooldownUntil,
            ewmaFirstFrameMs = current(siteId, now)?.ewmaFirstFrameMs,
            updatedAtMs = now,
        )
    }

    fun isCoolingDown(siteId: String): Boolean {
        val now = clock()
        val record = current(siteId, now) ?: return false
        return record.cooldownUntilMs > now
    }

    fun <T> orderCandidates(candidates: List<T>, siteIdOf: (T) -> String): List<T> {
        if (candidates.size <= 1) return candidates
        val now = clock()
        return candidates.withIndex()
            .sortedWith(
                compareBy<IndexedValue<T>>(
                    { item ->
                        val record = current(siteIdOf(item.value), now) ?: return@compareBy 0
                        when {
                            record.cooldownUntilMs > now -> 2
                            record.consecutiveFailures > 0 -> 1
                            else -> 0
                        }
                    },
                    { it.index },
                )
            )
            .map { it.value }
    }
}
