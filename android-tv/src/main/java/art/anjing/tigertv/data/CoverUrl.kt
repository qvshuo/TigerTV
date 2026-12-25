package art.anjing.tigertv.data

import art.anjing.tigertv.core.normalizeUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

fun normalizeCoverUrl(raw: String): String? =
    normalizeUrl(raw).takeIf { it.isNotEmpty() && it.toHttpUrlOrNull() != null }
