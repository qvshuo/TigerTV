package art.anjing.tigertv.core

import art.anjing.tigertv.shared.networkTimeoutsJson
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.*
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext

val MAX_RESPONSE_SIZE: Int get() = productDefaults.maxResponseBytes
private val redirectStatuses = setOf(301, 302, 303, 307, 308)

class HttpStatusException(val status: Int, message: String = "HTTP $status") : IllegalStateException(message)

class NetworkTimeoutException(val timeoutMillis: Long, message: String = "Request exceeded ${timeoutMillis}ms") : IllegalStateException(message)

fun configureClient(client: HttpClient) = client.config {
    followRedirects = false
    install(HttpTimeout)
}

@Serializable
internal data class NetworkTimeouts(
    val shelfDetailMs: Long,
    val catalogRequestMs: Long,
    val searchSiteMs: Long,
    val recommendationRequestMs: Long,
    val configRequestMs: Long,
    val searchConcurrency: Int,
    val userAgent: String,
)
internal val networkTimeouts by lazy { wireJson.decodeFromString<NetworkTimeouts>(networkTimeoutsJson) }
val USER_AGENT: String get() = networkTimeouts.userAgent

class Network(private val client: HttpClient) {
    suspend fun get(
        url: String, timeoutMillis: Long = networkTimeouts.catalogRequestMs,
        extraHeaders: Map<String, String> = emptyMap(), socketTimeoutMillis: Long = minOf(10_000, timeoutMillis),
    ): String = withTimeoutOrNull(timeoutMillis) {
        val socketDeadline = socketTimeoutMillis
        val connectDeadline = minOf(5_000, timeoutMillis)
        val initial = normalizeUrl(url)
        val initialOrigin = originKey(initial)
        var current = initial
        repeat(11) { hop ->
            var redirect: String? = null
            val sendExtra = extraHeaders.isNotEmpty() && originKey(current) == initialOrigin
            val result = client.prepareRequest(current) {
                method = HttpMethod.Get
                header(HttpHeaders.UserAgent, USER_AGENT)
                if (sendExtra) extraHeaders.forEach { (name, value) -> header(name, value) }
                timeout {
                    requestTimeoutMillis = timeoutMillis
                    connectTimeoutMillis = connectDeadline
                    this.socketTimeoutMillis = socketDeadline
                }
            }.execute { response ->
                val status = response.status.value
                if (status in redirectStatuses) {
                    val next = resolveUrl(current, response.headers[HttpHeaders.Location] ?: error("Missing redirect location"))
                    check(hop < 10) { "Too many redirects" }
                    redirect = next
                    null
                } else {
                    if (!response.status.isSuccess()) throw HttpStatusException(response.status.value)
                    val contentLength = response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
                    check((contentLength ?: 0L) <= MAX_RESPONSE_SIZE) { "Response exceeds 10 MiB limit" }
                    if (contentLength == 0L) return@execute ""
                    val initialCapacity = contentLength?.takeIf { it > 0L }?.toInt()?.plus(1)?.coerceAtMost(65_536) ?: 8192
                    val channel = response.bodyAsChannel()
                    var bytes = ByteArray(initialCapacity)
                    var size = 0
                    while (true) {
                        coroutineContext.ensureActive()
                        if (size == bytes.size) bytes = bytes.copyOf(minOf(bytes.size * 2, MAX_RESPONSE_SIZE + 1))
                        val read = channel.readAvailable(bytes, size, bytes.size - size)
                        if (read == -1) break
                        size += read
                        check(size <= MAX_RESPONSE_SIZE) { "Response exceeds 10 MiB limit" }
                    }
                    bytes.decodeToString(0, size)
                }
            }
            if (result != null) return@withTimeoutOrNull result
            current = redirect!!
        }
        error("Too many redirects")
    } ?: throw NetworkTimeoutException(timeoutMillis)
}

private fun originKey(url: String): String = runCatching {
    val parsed = Url(url)
    "${parsed.protocol.name}://${parsed.host.lowercase()}:${parsed.port}"
}.getOrDefault("")

/** Encode Unicode, spaces, and control characters; preserve existing escapes, plus signs and URL delimiters. */
fun normalizeUrl(raw: String): String {
    val trimmed = raw.trim()
    var asciiOnly = true
    for (i in 0 until trimmed.length) {
        if (trimmed[i].code !in 33..126) {
            asciiOnly = false
            break
        }
    }
    if (asciiOnly) return trimmed
    return buildString(trimmed.length + 16) {
        for (byte in trimmed.encodeToByteArray()) {
            val value = byte.toInt() and 255
            if (value in 33..126) append(value.toChar())
            else { append('%'); append("0123456789ABCDEF"[value shr 4]); append("0123456789ABCDEF"[value and 15]) }
        }
    }
}

internal fun apiUrl(api: String, parameters: Map<String, String>, depth: Int = 0): String {
    check(depth < 8) { "代理层级过深" }
    val builder = URLBuilder(normalizeUrl(api))
    val nested = builder.parameters["url"]
    if (nested != null && (nested.startsWith("http://") || nested.startsWith("https://"))) {
        builder.parameters["url"] = apiUrl(nested, parameters, depth + 1)
    } else {
        listOf("ac", "wd", "ids", "pg", "pagesize").forEach { builder.parameters.remove(it) }
        parameters.forEach { (key, value) -> builder.parameters[key] = value }
    }
    return builder.buildString()
}

private val urlSchemePattern = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")

internal fun resolveUrl(base: String, relative: String): String {
    val normBase = normalizeUrl(base)
    val normRel = normalizeUrl(relative)
    val builder = when {
        urlSchemePattern.containsMatchIn(normRel) -> URLBuilder(normRel)
        normRel.startsWith("//") -> URLBuilder("${Url(normBase).protocol.name}:$normRel")
        normRel.startsWith("#") -> URLBuilder(normBase).apply { encodedFragment = normRel.substring(1) }
        normRel.isEmpty() -> URLBuilder(normBase).apply { encodedFragment = "" }
        else -> URLBuilder(normBase).apply {
            encodedParameters.clear()
            trailingQuery = false
            encodedFragment = ""
            takeFrom(normRel)
        }
    }
    builder.encodedPath = normalizePathSegments(builder.encodedPath, keepTrailingSlash = true)
    return builder.buildString()
}
