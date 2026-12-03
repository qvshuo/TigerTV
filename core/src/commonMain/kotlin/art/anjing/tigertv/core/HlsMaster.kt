package art.anjing.tigertv.core

import io.ktor.http.URLBuilder
import io.ktor.http.encodedPath
import io.ktor.http.takeFrom

private val masterAttribute = Regex("([A-Z0-9-]+)=(\"[^\"]*\"|[^,]+)")
private fun masterAttributes(line: String) = masterAttribute.findAll(line.substringAfter(':'))
    .associate { it.groupValues[1] to it.groupValues[2].removeSurrounding("\"") }

/** Video URI to whether its timeline can be cut without changing a separate audio rendition. */
fun hlsVideoVariants(playlist: String, baseUrl: String): Map<String, Boolean> {
    val audioCodecs = hlsHeuristics.audioCodecs
    val lines = playlist.lineSequence().filter { it.isNotEmpty() }.toList()
    if (lines.firstOrNull() != "#EXTM3U" || lines.any {
        it.startsWith("#EXTINF:") || it.startsWith("#EXT-X-DEFINE:") || it.startsWith("#EXT-X-SESSION-KEY:")
    }) return emptyMap()
    fun resolve(uri: String): String? = uri.takeIf { it.isNotBlank() && !it.startsWith('#') && it.none(Char::isWhitespace) }
        ?.let { value -> runCatching {
            URLBuilder(normalizeUrl(baseUrl)).apply {
                takeFrom(normalizeUrl(value))
                // Media3 and browsers resolve dot segments before loading the child URI.
                encodedPath = normalizePathSegments(encodedPath, keepTrailingSlash = true)
            }.buildString()
        }.getOrNull() }
    val audio = lines.filter { it.startsWith("#EXT-X-MEDIA:") }.map(::masterAttributes)
        .filter { it["TYPE"] == "AUDIO" && "URI" in it }
    val audioUrls = audio.mapNotNull { it["URI"]?.let(::resolve) }.toSet()
    val audioGroups = audio.mapNotNull { it["GROUP-ID"] }.toSet()
    val variants = mutableMapOf<String, Boolean>()
    for ((index, line) in lines.withIndex()) {
        if (!line.startsWith("#EXT-X-STREAM-INF:")) continue
        val uri = lines.getOrNull(index + 1)?.let(::resolve) ?: return emptyMap()
        val attributes = masterAttributes(line)
        val codecs = attributes["CODECS"]?.split(',')
        if (uri in audioUrls || ("RESOLUTION" !in attributes && "VIDEO" !in attributes &&
                codecs?.all { it.trim().lowercase().substringBefore('.') in audioCodecs } == true)) continue
        val canCut = attributes["AUDIO"] !in audioGroups
        variants[uri] = variants[uri] != false && canCut
    }
    return variants
}
