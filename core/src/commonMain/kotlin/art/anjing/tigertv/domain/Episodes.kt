package art.anjing.tigertv.domain

import art.anjing.tigertv.shared.seasonsJson
import kotlinx.serialization.json.Json

private val seasonRules by lazy { Json.decodeFromString<Map<String, String>>(seasonsJson) }
private val seasonTag by lazy { Regex(seasonRules.getValue("pattern"), RegexOption.IGNORE_CASE) }

private val chineseTen = Regex("[一二三四五六七八九]?十[一二三四五六七八九]?")

fun libraryTitle(raw: String, folder: Int? = null): String {
    val title = raw.trim()
    val match = seasonTag.find(title)
    val base = match?.let { title.take(it.range.first).trim() }.orEmpty().ifEmpty { title }
    val rawNumber = match?.value?.filter { it.isDigit() || it in seasonRules.getValue("digits") || it == '十' }.orEmpty()
    val digits = seasonRules.getValue("digits")
    val number = rawNumber.toIntOrNull() ?: when {
        rawNumber.length == 1 && rawNumber != "十" -> digits.indexOf(rawNumber)
        chineseTen.matches(rawNumber) ->
            digits.indexOf(rawNumber.substringBefore("十").ifEmpty { "一" }) * 10 +
                digits.indexOf(rawNumber.substringAfter("十").ifEmpty { "零" })
        else -> null
    }
    if (number != null && folder != null && folder != number) return title
    return when (val season = folder ?: number) {
        null -> title
        0 -> "$base 特别篇"
        1 -> base
        else -> "$base 第${season}季"
    }
}

private val numberedEpisode by lazy { Regex(seasonRules.getValue("episodePattern")) }

fun episodeNumber(label: String) = numberedEpisode.matchEntire(label.substringBefore(" · "))?.groupValues?.get(1)?.toIntOrNull()

fun findFallbackEpisode(label: String, lines: List<PlaybackSource>): Pair<PlaybackSource, Int>? {
    if (label.isBlank()) return null
    val cleanLabel = label.substringBefore(" · ")
    val number = episodeNumber(cleanLabel)
    for (line in lines) {
        val indices = line.episodes.indices
        val exact = indices.filter { line.episodes[it].name == label }
        val index = when {
            exact.isNotEmpty() -> exact.singleOrNull()
            cleanLabel == "正片" && line.episodes.size == 1 -> 0
            else -> indices.singleOrNull {
                val name = line.episodes[it].name
                name == cleanLabel || (number != null && episodeNumber(name) == number)
            }
        }
        if (index != null) return line to index
    }
    return null
}

fun List<EpisodeLink>.hasUniqueName(index: Int): Boolean {
    val name = getOrNull(index)?.name ?: return false
    return name.isNotBlank() && indices.none { it != index && this[it].name == name }
}

sealed interface NextEpisode {
    data class Direct(val episode: EpisodeLink) : NextEpisode
    data class Resolve(val number: Int) : NextEpisode
}

fun nextEpisode(episodes: List<EpisodeLink>, index: Int, preferShelf: Boolean, local: Boolean): NextEpisode? {
    val following = episodes.getOrNull(index + 1)
    val number = if (preferShelf) episodeNumber(episodes[index].name) else null
    if (number == null) return following?.let { NextEpisode.Direct(it) }
    if (number == Int.MAX_VALUE) return null
    if (local && following != null && episodeNumber(following.name) == number + 1) return NextEpisode.Direct(following)
    return NextEpisode.Resolve(number + 1)
}
