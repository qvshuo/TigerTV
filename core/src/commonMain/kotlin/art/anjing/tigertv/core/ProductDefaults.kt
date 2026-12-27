package art.anjing.tigertv.core

import art.anjing.tigertv.shared.productDefaultsJson
import kotlinx.serialization.Serializable

@Serializable
data class ProductDefaults(
    val autoNext: Boolean,
    val rememberSpeed: Boolean,
    val danmakuEnabled: Boolean,
    val searchHistoryLimit: Int,
    val hlsPrefetchSegments: Int,
    val hlsPrefetchConcurrency: Int,
    val forwardBufferSeconds: Int,
    val playbackSpeeds: List<Float>,
    val maxWorkRecords: Int,
    val maxEpisodePositions: Int,
    val maxDanmakuEntries: Int,
    val searchCacheTtlMs: Long,
    val searchCacheMaxEntries: Int,
    val searchCacheMaxResults: Int,
    val searchMaxPages: Int,
    val searchPageSize: Int,
    val shelfIndexTtlMs: Long,
    val detailPrefetchConcurrency: Int,
    val detailCacheTtlMs: Long,
    val detailCacheMaxEntries: Int,
    val doubanPageSize: Int,
    val doubanFreshTtlMs: Long,
    val doubanStaleTtlMs: Long,
    val maxResponseBytes: Int,
    val sourceCooldownMs: Long,
    val sourceHealthTtlMs: Long,
    val sourceFailureThreshold: Int,
    val shelfMinFreeBytes: Long,
)

val productDefaults by lazy { wireJson.decodeFromString<ProductDefaults>(productDefaultsJson) }
