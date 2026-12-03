package art.anjing.tigertv.ui.home

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.style.TextOverflow
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import art.anjing.tigertv.data.normalizeCoverUrl
import art.anjing.tigertv.domain.HotSearchItem
import art.anjing.tigertv.ui.components.MediaCard
import art.anjing.tigertv.ui.components.MediaCardDetails
import art.anjing.tigertv.ui.components.UiMetrics
import art.anjing.tigertv.ui.components.WorkPoster

private val DOUBAN_HEADERS = mapOf("Referer" to "https://m.douban.com/")

internal fun LazyListScope.hotSearchRows(
    titles: List<HotSearchItem>, restoreCardId: String?, cardFocus: FocusRequester,
    onSearch: (HotSearchItem) -> Unit,
) {
    items(titles.chunked(5), key = { "hot-${it.first().id}" }) { row ->
        Row(Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(UiMetrics.cardGap)) {
            row.forEach { item ->
                MediaCard(onClick = { onSearch(item) }, modifier = Modifier.weight(1f)
                    .then(if (item.id == restoreCardId) Modifier.focusRequester(cardFocus) else Modifier)) {
                    WorkPoster(
                        workId = "hot:${item.id}",
                        urls = listOfNotNull(normalizeCoverUrl(item.poster)),
                        title = item.title,
                        headers = DOUBAN_HEADERS,
                        modifier = Modifier.fillMaxWidth().aspectRatio(2f / 3f),
                    )
                    MediaCardDetails(
                        title = if (item.year.isBlank()) item.title else "${item.title} (${item.year})",
                        footer = item.status
                    ) {
                        Text(item.rating?.let { "评分 %.1f · %d人".format(it, item.ratingCount) } ?: "暂无评分",
                            style = MaterialTheme.typography.bodySmall, maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            repeat(5 - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }
}
