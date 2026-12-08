package art.anjing.tigertv.core

import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
internal data class DanmakuSelectionRules(
    val render: DanmakuRenderRules,
    val platformPriority: List<List<String>>,
    val durationDivisor: Long,
    val minimumToleranceMs: Long,
    val maximumToleranceMs: Long,
    val minimumCountRatio: Long,
    val matchThreshold: Double,
    val episodeMatchThreshold: Double,
    val minimumFuzzyLength: Int,
    val ambiguityGap: Double,
    val searchTimeoutMs: Long,
    val episodesTimeoutMs: Long,
    val trackTimeoutMs: Long,
    val manualTrackTimeoutMs: Long,
    val autoTimeoutMs: Long,
    val requestBudget: Int,
    val directoryTtlMs: Long,
    val trackTtlMs: Long,
    val directoryCacheEntries: Int,
    val trackMemoryCacheEntries: Int,
    val diskCacheEntries: Int,
    val retryAttempts: Int,
    val retryDelayMs: Long,
    val loading: DanmakuLoadingLabels,
    val errors: DanmakuErrorLabels,
    val textPatterns: DanmakuTextPatterns,
)

@Serializable
internal data class DanmakuLoadingLabels(
    val search: String,
    val episodes: String,
    val track: String,
)

@Serializable
internal data class DanmakuErrorLabels(
    val unreachable: String,
    val restricted: String,
    val timeout: String,
    val service: String,
    val notFound: String,
)

enum class DanmakuErrorKind {
    Unreachable,
    Restricted,
    Timeout,
    Service,
    NotFound,
    ;

    val label: String
        get() = when (this) {
            Unreachable -> selectionRules.errors.unreachable
            Restricted -> selectionRules.errors.restricted
            Timeout -> selectionRules.errors.timeout
            Service -> selectionRules.errors.service
            NotFound -> selectionRules.errors.notFound
        }
}

internal class DanmakuServiceException(message: String) : IllegalStateException(message)

fun classifyDanmakuError(error: Throwable): DanmakuErrorKind {
    var current: Throwable? = error
    repeat(8) {
        val item = current ?: return@repeat
        when (item) {
            is HttpStatusException -> return when {
                item.status == 401 || item.status == 403 || item.status == 429 -> DanmakuErrorKind.Restricted
                item.status == 408 || item.status == 504 -> DanmakuErrorKind.Timeout
                else -> DanmakuErrorKind.Service
            }
            is NetworkTimeoutException,
            is HttpRequestTimeoutException,
            is ConnectTimeoutException,
            is SocketTimeoutException,
            is TimeoutCancellationException -> return DanmakuErrorKind.Timeout
            is DanmakuServiceException -> return DanmakuErrorKind.Service
            is IllegalStateException -> {
                val msg = item.message.orEmpty()
                if (msg.contains("timed out", ignoreCase = true) || msg.contains("timeout", ignoreCase = true)) {
                    return DanmakuErrorKind.Timeout
                }
                if (msg.startsWith("Response exceeds") || msg == "Too many redirects" || msg == "Missing redirect location") {
                    return DanmakuErrorKind.Service
                }
            }
        }
        val name = item::class.simpleName.orEmpty()
        if (name.contains("Timeout", ignoreCase = true)) return DanmakuErrorKind.Timeout
        if (name.contains("Serialization", ignoreCase = true) || name.contains("Json", ignoreCase = true)) {
            return DanmakuErrorKind.Service
        }
        current = item.cause
    }
    return DanmakuErrorKind.Unreachable
}

internal fun isTransientDanmakuError(error: Throwable): Boolean {
    var current: Throwable? = error
    repeat(8) {
        val item = current ?: return@repeat
        when (item) {
            is HttpStatusException -> return item.status == 408 || item.status >= 500
            is DanmakuServiceException -> return false
            is NetworkTimeoutException,
            is HttpRequestTimeoutException,
            is ConnectTimeoutException,
            is SocketTimeoutException,
            is TimeoutCancellationException -> return true
        }
        val name = item::class.simpleName.orEmpty()
        if (name.contains("Serialization", ignoreCase = true) || name.contains("Json", ignoreCase = true)) return false
        current = item.cause
    }
    val kind = classifyDanmakuError(error)
    return kind == DanmakuErrorKind.Timeout || kind == DanmakuErrorKind.Unreachable
}
@Serializable
internal data class DanmakuTextPatterns(
    val titleSpacing: String,
    val ambiguousPart: String,
    val numericSeparator: String,
    val season: String,
    val ordinal: String,
    val englishEpisode: String,
    val date: String,
    val part: String,
    val variantPart: String,
    val numberedPart: String,
    val special: String,
    val bonus: String,
    val blooper: String,
    val metadata: String,
    val sourceSuffix: String,
    val year: String,
    val alias: String,
)
internal val selectionRules by lazy { wireJson.decodeFromString<DanmakuSelectionRules>(danmakuSelectionJson) }
private val platformPriorityMap by lazy {
    buildMap {
        selectionRules.platformPriority.forEachIndexed { index, group ->
            for (name in group) put(name, index)
        }
    }
}

/** Probe order only; this does not identify a show's distributor. */
fun danmakuProbePriority(source: String): Int =
    platformPriorityMap[source.lowercase()] ?: selectionRules.platformPriority.size

private fun scrollingCommentCount(comments: List<DanmakuComment>): Int {
    var count = 0
    for (i in 0 until comments.size) {
        if (comments[i].mode == 1) count++
    }
    return count
}

/** Compare counts only after title/episode matching; duration guards against different cuts. */
fun shouldUpgradeDanmaku(
    current: DanmakuTrack,
    next: DanmakuTrack,
    currentCount: Int = scrollingCommentCount(current.comments),
    nextCount: Int = scrollingCommentCount(next.comments),
): Boolean {
    val oldDuration = current.referenceDurationMs ?: return false
    val newDuration = next.referenceDurationMs ?: return false
    if (oldDuration <= 0 || newDuration <= 0 || currentCount <= 0) return false
    val rules = selectionRules
    val tolerance = (minOf(oldDuration, newDuration) / rules.durationDivisor)
        .coerceIn(rules.minimumToleranceMs, rules.maximumToleranceMs)
    if (kotlin.math.abs(oldDuration - newDuration) > tolerance) return false
    return nextCount.toLong() >= currentCount.toLong() * rules.minimumCountRatio
}

@Serializable
data class DanmakuRenderRules(
    val lifetimeMs: Long, val fontSizeTv: Float, val fontSizeWeb: Float, val lineHeight: Float,
    val gapEm: Float, val stroke: Float, val lanes: Int, val visibleLimit: Int,
    val statusDurationMs: Long,
) {
    fun fits(width: Float, previous: Float, incoming: Float, elapsedMs: Long, gap: Float): Boolean {
        if (elapsedMs >= lifetimeMs) return true
        val phase = elapsedMs.toFloat() / lifetimeMs
        return phase * (width + previous) - previous >= gap &&
            width - (1 - phase) * (width + incoming) >= gap
    }
}

val danmakuRenderRules: DanmakuRenderRules get() = selectionRules.render
val danmakuTrackTtlMs: Long get() = selectionRules.trackTtlMs
