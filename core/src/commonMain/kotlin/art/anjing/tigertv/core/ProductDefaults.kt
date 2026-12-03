package art.anjing.tigertv.core

import kotlinx.serialization.Serializable

@Serializable
data class ProductDefaults(
    val autoNext: Boolean,
    val rememberSpeed: Boolean,
    val filterAds: Boolean,
    val danmakuEnabled: Boolean,
    val searchHistoryLimit: Int,
    val hlsPrefetchSegments: Int,
    val hlsPrefetchConcurrency: Int,
    val forwardBufferSeconds: Int,
)

val productDefaults by lazy { wireJson.decodeFromString<ProductDefaults>(productDefaultsJson) }
