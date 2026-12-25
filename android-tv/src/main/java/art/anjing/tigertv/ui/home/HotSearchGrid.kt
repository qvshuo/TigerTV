package art.anjing.tigertv.ui.home

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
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
                        modifier = Modifier.fillMaxWidth().aspectRatio(UiMetrics.posterAspectRatio),
                    )
                    MediaCardDetails(item.title, item.year, item.rating?.let { "%.1f".format(it) }.orEmpty(), item.status)
                }
            }
            repeat(5 - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }
}
