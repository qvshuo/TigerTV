package art.anjing.tigertv.core

import art.anjing.tigertv.domain.foldWidth as folded
import kotlin.math.ceil

private fun chineseNumber(value: String): Int? {
    if (value.isEmpty()) return null
    var ascii = 0
    var allAscii = true
    for (i in 0 until value.length) {
        val d = value[i] - '0'
        if (d !in 0..9) {
            allAscii = false
            break
        }
        ascii = ascii * 10 + d
    }
    if (allAscii) return if (value.length <= 9 && ascii > 0) ascii else value.toIntOrNull()?.takeIf { it > 0 }
    if ('十' !in value && '百' !in value) {
        var result = 0L
        for (c in value) {
            val d = when (c) {
                '两', '兩' -> 2
                '〇' -> 0
                else -> "零一二三四五六七八九".indexOf(c).takeIf { it >= 0 } ?: return null
            }
            result = result * 10 + d
            if (result > Int.MAX_VALUE) return null
        }
        return result.toInt().takeIf { it > 0 }
    }
    var sum = 0L
    var digit = 0
    for (c in value) when (c) {
        in "零〇一二两兩三四五六七八九" -> digit = when (c) {
            '两', '兩' -> 2
            '〇' -> 0
            else -> "零一二三四五六七八九".indexOf(c)
        }
        '十', '百' -> {
            sum += (if (digit == 0) 1L else digit.toLong()) * if (c == '十') 10L else 100L
            if (sum > Int.MAX_VALUE) return null
            digit = 0
        }
        else -> return null
    }
    val total = sum + digit
    return if (total in 1L..Int.MAX_VALUE) total.toInt() else null
}

private val seasonPattern = Regex(selectionRules.textPatterns.season, RegexOption.IGNORE_CASE)
private fun parseSeason(text: String): Int? = seasonPattern.find(text)
    ?.let { chineseNumber(it.groupValues[1].ifEmpty { it.groupValues[2] }) }
fun danmakuSeason(title: String): Int? = parseSeason(folded(title))

private val fromTag = Regex(selectionRules.textPatterns.sourceSuffix, RegexOption.IGNORE_CASE)
private val metadataTag = Regex(selectionRules.textPatterns.metadata, RegexOption.IGNORE_CASE)
private val yearTag = Regex(selectionRules.textPatterns.year)
private val aliasTag = Regex(selectionRules.textPatterns.alias, RegexOption.IGNORE_CASE)
private val titleSpacing = Regex(selectionRules.textPatterns.titleSpacing)
private val numericRun = Regex("[0-9]+")
private val numberSeparator = Regex(selectionRules.textPatterns.numericSeparator)
private fun matchKey(value: String): String = numberSeparator.split(value.lowercase()).joinToString("+") { part ->
    numericRun.replace(titleSpacing.replace(part, "")) { match -> match.value.trimStart('0').ifEmpty { "0" } }
}

private fun similarity(left: String, right: String, threshold: Double = selectionRules.matchThreshold): Double {
    if (left.isEmpty() || right.isEmpty()) return 0.0
    if (left == right) return 1.0
    val size = maxOf(left.length, right.length)
    val rules = selectionRules
    if (minOf(left.length, right.length) < rules.minimumFuzzyLength ||
        minOf(left.length, right.length) < size * threshold ||
        numericRun.findAll(left).map { it.value }.toList() != numericRun.findAll(right).map { it.value }.toList()) return 0.0
    val limit = ceil(size * (1 - threshold)).toInt()
    val row = IntArray(right.length + 1) { it }
    for (i in 1..left.length) {
        val start = maxOf(1, i - limit)
        val end = minOf(right.length, i + limit)
        var diagonal = row[start - 1]
        row[start - 1] = if (start == 1) i else limit + 1
        var minimum = limit + 1
        for (j in start..end) {
            val previous = row[j]
            row[j] = minOf(previous + 1, row[j - 1] + 1, diagonal + if (left[i - 1] == right[j - 1]) 0 else 1)
            minimum = minOf(minimum, row[j])
            diagonal = previous
        }
        if (minimum > limit) return 0.0
    }
    return 1.0 - row.last().toDouble() / size
}

private data class WorkTitle(val main: String, val key: String, val names: Set<String>, val year: Int?, val season: Int?, val specialTag: String?)

private fun workTitle(raw: String): WorkTitle {
    val text = metadataTag.replace(fromTag.replace(folded(raw), ""), "")
    val year = yearTag.find(text)?.let { it.groupValues[1].ifEmpty { it.groupValues[2] }.toInt() }
    val aliases = aliasTag.findAll(text).map { it.groupValues[1] }
    val main = yearTag.replace(aliasTag.replace(text, ""), "").filterNot { it == '《' || it == '》' }.trim()
    fun key(name: String) = matchKey(seasonPattern.replace(name, ""))
    val primary = key(main)
    return WorkTitle(
        main, primary, (sequenceOf(primary) + aliases.map(::key)).filter { it.isNotEmpty() }.toSet(),
        year, parseSeason(main), specialEpisode.find(main)?.value?.lowercase(),
    )
}

private data class TitleIdentity(val main: String, val year: Int?, val season: Int)
private data class TitleMatch(val rank: Int, val score: Double, val identity: TitleIdentity)

private fun titleMatch(expected: WorkTitle, actual: WorkTitle, expectedYear: Int?, expectedSeason: Int): TitleMatch? {
    if (expectedYear != null && actual.year != null && expectedYear != actual.year) return null
    if (expectedSeason != (actual.season ?: 1) || actual.key.isEmpty()) return null
    if (expected.specialTag != actual.specialTag) return null
    val score = if (expected.names.any { it in actual.names }) 1.0
        else expected.names.maxOfOrNull { left -> actual.names.maxOf { similarity(left, it) } } ?: return null
    if (score < selectionRules.matchThreshold) return null
    val rank = when {
        expected.key == actual.key && expectedYear != null && expectedYear == actual.year -> 0
        expected.key == actual.key -> 1
        score == 1.0 -> 2
        else -> 3
    }
    return TitleMatch(rank, score, TitleIdentity(actual.key, actual.year, actual.season ?: 1))
}

fun danmakuTitleRank(query: String, candidate: String, year: String = "", season: Int? = null): Int? {
    val expected = workTitle(query)
    val expectedYear = expected.year ?: year.toIntOrNull()?.takeIf { it in 1900..2099 }
    val expectedSeason = (season ?: expected.season) ?: 1
    return titleMatch(expected, workTitle(candidate), expectedYear, expectedSeason)?.rank
}

fun danmakuTitleCandidates(query: String, candidates: List<DanmakuTitle>, year: String, season: Int?): List<Pair<Int, DanmakuTitle>> {
    val expected = workTitle(query)
    val expectedYear = expected.year ?: year.toIntOrNull()?.takeIf { it in 1900..2099 }
    val expectedSeason = (season ?: expected.season) ?: 1
    val matches = candidates.mapNotNull { item ->
        titleMatch(expected, workTitle(item.title), expectedYear, expectedSeason)?.let { it to item }
    }
    val rank = matches.minOfOrNull { it.first.rank } ?: return emptyList()
    val groups = matches.filter { it.first.rank == rank }.groupBy { it.first.identity }.values
        .sortedByDescending { group -> group.maxOf { it.first.score } }
    val best = groups.first()
    val runnerUp = groups.getOrNull(1)
    if (runnerUp != null && best.maxOf { it.first.score } - runnerUp.maxOf { it.first.score } < selectionRules.ambiguityGap) return emptyList()
    return best.map { (match, item) -> match.rank to item }
}

fun danmakuSearchKeyword(query: String): String = workTitle(query).main

private val chineseEpisode = Regex(selectionRules.textPatterns.ordinal)
private val englishEpisode = Regex(selectionRules.textPatterns.englishEpisode, RegexOption.IGNORE_CASE)
private val dateEpisode = Regex(selectionRules.textPatterns.date)
private val specialEpisode = Regex(selectionRules.textPatterns.special, RegexOption.IGNORE_CASE)
private val bonusEpisode = Regex(selectionRules.textPatterns.bonus)
private val blooperEpisode = Regex(selectionRules.textPatterns.blooper)
private val episodePart = Regex(selectionRules.textPatterns.part)
private val variantPart = Regex(selectionRules.textPatterns.variantPart)
private val numberedPart = Regex(selectionRules.textPatterns.numberedPart)
private val ambiguousPart = Regex(selectionRules.textPatterns.ambiguousPart)
internal enum class EpisodeKind { Episode, Period }

internal data class EpisodeLabel(
    val number: Int?, val date: String?, val season: Int?, val kind: EpisodeKind?, val part: String?, val variant: String?,
)

internal fun episodeLabel(label: String): EpisodeLabel? {
    val text = metadataTag.replace(folded(label), "").trim()
    // After an explicit separator, the remainder can be a synopsis (e.g. “出发前采”).
    val heading = text.substringBefore(':')
    val subtitle = text.substringAfter(':', "").trimStart()
    val headingVariant = specialEpisode.find(heading)
    val variant = when {
        bonusEpisode.containsMatchIn(heading) -> "加更"
        blooperEpisode.containsMatchIn(heading) -> "花絮特辑"
        else -> (headingVariant ?: specialEpisode.find(subtitle)?.takeIf { it.range.first == 0 })
            ?.value?.lowercase()?.let(::specialKind)
    }
    if (ambiguousPart.containsMatchIn(heading)) return null
    val date = dateEpisode.find(text)
    val part = episodePart.find(heading)?.groupValues?.get(1)
        ?: numberedPart.find(heading)?.groupValues?.get(1)?.let(::chineseNumber)?.toString()
        ?: headingVariant?.let { variantPart.find(heading.substring(it.range.last + 1))?.groupValues?.get(1) }
    val ordinal = chineseEpisode.findAll(heading).firstNotNullOfOrNull { match ->
        chineseNumber(match.groupValues[1])?.takeIf { it < 10000 }?.let { it to match.groupValues[2] }
    }
    val number = ordinal?.first
        ?: englishEpisode.find(heading)?.groupValues?.get(1)?.let(::chineseNumber)
        ?: heading.takeIf { date == null && numericRun.matches(it) }?.let(::chineseNumber)
    return EpisodeLabel(number, date?.groupValues?.drop(1)?.joinToString(""), parseSeason(heading),
        ordinal?.let { if (it.second == "期") EpisodeKind.Period else EpisodeKind.Episode }, part, variant)
}

private fun specialKind(value: String): String = when (value) {
    "特别", "特别篇", "sp", "special" -> "特别篇"
    "番外", "extra" -> "番外"
    "trailer", "preview" -> "预告"
    else -> value
}

private fun episodeKey(text: String) = matchKey(seasonPattern.replace(metadataTag.replace(folded(text), ""), ""))

fun matchingDanmakuEpisode(episodes: List<DanmakuEpisode>, label: String, season: Int?): DanmakuEpisode? {
    val target = episodeLabel(label) ?: return null
    if (target.season != null && season != null && target.season != season) return null
    val expectedSeason = (target.season ?: season) ?: 1
    val targetKey by lazy(LazyThreadSafetyMode.NONE) { episodeKey(label) }
    val threshold = selectionRules.episodeMatchThreshold
    val requiredGap = if (target.number != null || target.date != null) 1.0 else selectionRules.ambiguityGap
    var hasExplicitNumber = false
    var bestEpisode: DanmakuEpisode? = null
    var bestScore = -1.0
    var secondScore = -1.0
    for (episode in episodes) {
        val title = episodeLabel(episode.title) ?: continue
        val actualSeason = title.season ?: episode.season
        if (actualSeason != null && actualSeason != expectedSeason) continue
        if (target.variant != title.variant || target.part != title.part) continue
        if (target.kind != null && title.kind != null && target.kind != title.kind) continue
        if (title.number != null) hasExplicitNumber = true
        if (target.date != null && title.date != null && target.date != title.date) continue
        val score = when {
            target.number != null && title.number != null && target.number != title.number -> continue
            target.date != null && target.date == title.date -> if (title.number == target.number) 4.0 else 3.0
            target.number != null && target.number == title.number -> if (target.date == title.date) 4.0 else 2.0
            target.number != null && title.number == null && target.number == chineseNumber(episode.number.trim()) -> 1.0
            target.number != null || target.date != null || title.number != null || title.date != null -> continue
            else -> similarity(targetKey, episodeKey(episode.title), threshold).takeIf { it >= threshold } ?: continue
        }
        if (score > bestScore) {
            if (episode.id != bestEpisode?.id) secondScore = bestScore
            bestScore = score
            bestEpisode = episode
        } else if (episode.id != bestEpisode?.id && score > secondScore) {
            secondScore = score
        }
    }
    if (target.number != null && bestScore == 1.0 && hasExplicitNumber) return null
    val match = bestEpisode ?: return null
    return match.takeIf { secondScore < 0.0 || bestScore - secondScore >= requiredGap }
}
