package art.anjing.tigertv.ui.detail

import androidx.activity.compose.BackHandler

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.tv.material3.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import art.anjing.tigertv.R
import art.anjing.tigertv.core.normalizeUrl
import art.anjing.tigertv.domain.EpisodeLink
import art.anjing.tigertv.domain.FetchResponse
import art.anjing.tigertv.domain.SearchResult
import art.anjing.tigertv.domain.displaySourceName
import art.anjing.tigertv.ui.components.UiSpacing
import art.anjing.tigertv.ui.components.UiMetrics
import art.anjing.tigertv.ui.components.ScreenTitle
import art.anjing.tigertv.ui.components.SectionHeading
import art.anjing.tigertv.ui.components.SelectionChip
import art.anjing.tigertv.ui.components.ErrorMessage
import art.anjing.tigertv.ui.components.ActionButton
import art.anjing.tigertv.ui.components.primaryActionBorder
import art.anjing.tigertv.ui.components.primaryActionColors
import art.anjing.tigertv.ui.components.LoadingIndicator
import art.anjing.tigertv.ui.components.LoadingOverlay
import art.anjing.tigertv.ui.components.WorkPoster
import art.anjing.tigertv.ui.player.HlsPlaylistCache
import art.anjing.tigertv.ui.player.PlaybackPreferences
import art.anjing.tigertv.ui.player.mayFilterHls
import art.anjing.tigertv.ui.requestFocusSafely
import art.anjing.tigertv.ui.viewmodel.TigerTVViewModel
import art.anjing.tigertv.data.normalizeCoverUrl

private data class SourceViewport(val index: Int, val offset: Int, val overviewHeight: Int)

@OptIn(ExperimentalTvMaterial3Api::class, ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
fun DetailScreen(viewModel: TigerTVViewModel, onBack: () -> Unit, onPlay: (Int) -> Unit) {
    BackHandler(onBack = onBack)
    val result = viewModel.selectedResult
    val response = viewModel.fetchResponse
    val sources = viewModel.availableSources
    val episodes = viewModel.episodes
    LaunchedEffect(sources, viewModel.isFetching) {
        if (!viewModel.isFetching) viewModel.preloadDetails(sources)
    }
    fun isEmpty(source: SearchResult) = viewModel.cachedDetail(source)?.playSources?.isEmpty() == true
    val preferredEpisode = viewModel.resumeEpisodeIndex
    val currentEpisode = episodes.getOrNull(preferredEpisode)
    val restoredEpisode = viewModel.returnEpisodeIndex
    val selectedEpisode = restoredEpisode ?: viewModel.selectedEpisodeIndex
    val hasResumePosition = viewModel.resumePositionMillis > 0
    val context = LocalContext.current
    val playbackPreferences = remember(context) { PlaybackPreferences.of(context) }
    LaunchedEffect(response?.site, response?.vodId, currentEpisode?.url) {
        val episodeUrl = currentEpisode?.url ?: return@LaunchedEffect
        val uri = normalizeUrl(episodeUrl).toUri()
        if (mayFilterHls(uri)) {
            HlsPlaylistCache.prefetch(uri, playbackPreferences.filterAds)
        }
    }
    val overviewDetail = viewModel.detailPreview
    val focusSource = result?.takeUnless(::isEmpty) ?: sources.firstOrNull { !isEmpty(it) }
    val gridState = rememberLazyGridState()
    val scope = rememberCoroutineScope()
    val playFocus = remember { FocusRequester() }
    val sourceFocus = remember { FocusRequester() }
    val episodeFocus = remember { FocusRequester() }
    val episodeShortcutFocus = remember { FocusRequester() }
    var entryFocusRequested by remember { mutableStateOf(false) }
    var restoreRetryFocus by remember { mutableStateOf(false) }
    var sourceViewport by remember { mutableStateOf<SourceViewport?>(null) }

    // Only re-anchor when a new response changes the content below the focused resource.
    LaunchedEffect(viewModel.isFetching, response) {
        val (index, offset) = sourceViewport ?: return@LaunchedEffect
        gridState.requestScrollToItem(index, offset)
    }

    LaunchedEffect(viewModel.isFetching, response, restoredEpisode) {
        if (viewModel.returnToResources) return@LaunchedEffect
        if (viewModel.isFetching || viewModel.fetchErrorMessage != null) return@LaunchedEffect
        if (restoredEpisode != null && restoredEpisode in episodes.indices) {
            val itemKey = "episode-$restoredEpisode"
            val hasLines = (response?.playSources?.size ?: 0) > 1
            if (gridState.layoutInfo.visibleItemsInfo.none { it.key == itemKey }) {
                gridState.scrollToItem((if (hasLines) 4 else 3) + restoredEpisode)
            }
            val visible = withTimeoutOrNull(2_000) {
                snapshotFlow { gridState.layoutInfo.visibleItemsInfo.any { it.key == itemKey } }.first { it }
            } == true
            if (visible) requestFocusSafely(episodeFocus)
            viewModel.clearReturnEpisode()
        } else if (!entryFocusRequested) {
            if (episodes.isNotEmpty()) requestFocusSafely(playFocus)
            else if (sources.isNotEmpty()) requestFocusSafely(sourceFocus)
        }
        entryFocusRequested = true
    }

    LaunchedEffect(viewModel.returnToResources, focusSource?.resourceId) {
        if (viewModel.returnToResources && focusSource != null) {
            entryFocusRequested = true
            gridState.scrollToItem(1)
            requestFocusSafely(sourceFocus)
            viewModel.clearReturnToResources()
        }
    }

    val focusInset = with(LocalDensity.current) { UiSpacing.sm.toPx() }
    val focusScroll = remember(focusInset) { DetailFocusScroll(focusInset) }
    CompositionLocalProvider(LocalBringIntoViewSpec provides focusScroll) {
        Column(Modifier.fillMaxSize().onPreviewKeyEvent {
            if (it.type == KeyEventType.KeyDown) {
                when (it.key) {
                    Key.DirectionUp, Key.DirectionDown, Key.DirectionLeft, Key.DirectionRight -> {
                        entryFocusRequested = true
                        sourceViewport = null
                        restoreRetryFocus = false
                    }
                }
            }
            false
        }.padding(horizontal = UiMetrics.pageHorizontalPadding, vertical = UiMetrics.pageVerticalPadding)) {
            ScreenTitle(overviewDetail?.vodName.orEmpty().ifBlank { result?.vodName.orEmpty() }, Modifier.fillMaxWidth())
            Spacer(Modifier.height(UiSpacing.compact))
            BoxWithConstraints(Modifier.weight(1f)) {
                val viewportHeight = maxHeight
                LazyVerticalGrid(
                    state = gridState,
                    columns = GridCells.Fixed(4),
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = ChoiceInset, end = ChoiceInset, top = UiSpacing.sm, bottom = UiSpacing.lg),
                    horizontalArrangement = Arrangement.spacedBy(ChoiceGap),
                    verticalArrangement = Arrangement.spacedBy(UiSpacing.choiceRow)
                ) {
                    if (result != null) {
                        item(key = "overview", span = { GridItemSpan(maxLineSpan) }) {
                            val minimumHeight = with(LocalDensity.current) { (sourceViewport?.overviewHeight ?: 0).toDp() }
                            DetailOverview(result, overviewDetail, response?.vodPic, viewModel.coverFallbacks[result.coverKey],
                                currentEpisode, !viewModel.isFetching && response != null && currentEpisode != null,
                                hasResumePosition, viewModel.recentEpisodeUnavailable, { onPlay(preferredEpisode) }, playFocus,
                                if (focusSource != null) {
                                    {
                                        scope.launch {
                                            if (gridState.layoutInfo.visibleItemsInfo.none { it.key == "sources" }) {
                                                gridState.scrollToItem(1)
                                            }
                                            requestFocusSafely(sourceFocus)
                                        }
                                    }
                                } else null,
                                if (currentEpisode != null) {
                                    {
                                        scope.launch {
                                            val index = if ((response?.playSources?.size ?: 0) > 1) 4 else 3
                                            gridState.scrollToItem(index + preferredEpisode)
                                            requestFocusSafely(episodeShortcutFocus)
                                        }
                                    }
                                } else null, modifier = Modifier.heightIn(min = minimumHeight))
                        }
                    }
                    item(key = "sources", span = { GridItemSpan(maxLineSpan) }) {
                        val configured = viewModel.configuredSites
                        val (recommended, other, counts) = remember(sources, configured) {
                            val rec = configured.filter { it.recommendation != null }.mapTo(HashSet()) { it.id }
                            val (r, o) = sources.partition { it.siteId in rec }
                            Triple(r, o, sources.groupingBy { it.site }.eachCount())
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(UiSpacing.choiceRow)) {
                            SectionHeading("资源", Modifier.padding(top = UiSpacing.sm))
                            for ((title, group) in listOf("推荐资源" to recommended, "其他资源" to other)) {
                                if (group.isEmpty()) continue
                                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Normal)
                                val columns = 6
                                BoxWithConstraints(Modifier.fillMaxWidth()) {
                                    val choiceWidth = with(LocalDensity.current) {
                                        ((maxWidth.roundToPx() - ChoiceGap.roundToPx() * (columns - 1)) / columns).toDp()
                                    }
                                    FlowRow(maxItemsInEachRow = columns,
                                        horizontalArrangement = Arrangement.spacedBy(ChoiceGap),
                                        verticalArrangement = Arrangement.spacedBy(UiSpacing.choiceRow)) {
                                        group.forEach { source ->
                                            key(source.resourceId) {
                                                val active = source.resourceId == result?.resourceId
                                                val busy = (active && viewModel.isFetching) || viewModel.isDetailLoading(source)
                                                val label = displaySourceName(source.site)
                                                val title = when {
                                                    source.ambiguousSiteName -> "$label · ${source.siteId} · ${source.vodId}"
                                                    counts.getValue(source.site) > 1 -> "$label · ${source.vodId}"
                                                    else -> label
                                                }
                                                ResourceChoice(title, active, loading = busy, enabled = !isEmpty(source),
                                                    modifier = Modifier.width(choiceWidth).then(
                                                        if (source.coverKey == focusSource?.coverKey) Modifier.focusRequester(sourceFocus) else Modifier
                                                    )) {
                                                    if (!active) {
                                                        entryFocusRequested = true
                                                        restoreRetryFocus = false
                                                        val visible = gridState.layoutInfo.visibleItemsInfo
                                                        val overviewHeight = visible.firstOrNull { it.key == "overview" }?.size?.height ?: 0
                                                        sourceViewport = visible.firstOrNull { it.key == "sources" }
                                                            ?.let { SourceViewport(it.index, -it.offset.y, overviewHeight) }
                                                        viewModel.selectResult(source)
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    val lines = response?.playSources.orEmpty()
                    if (lines.size > 1) {
                        item(key = "lines", span = { GridItemSpan(maxLineSpan) }) {
                            Column(verticalArrangement = Arrangement.spacedBy(UiSpacing.choiceRow)) {
                                SectionHeading("线路", Modifier.padding(top = UiSpacing.sm))
                                lines.withIndex().chunked(4).forEach { row ->
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(ChoiceGap)) {
                                        row.forEach { (index, line) ->
                                            ResourceChoice(line.name, viewModel.selectedPlaybackSourceIndex == index,
                                                modifier = Modifier.weight(1f)) { viewModel.selectPlaybackSource(index) }
                                        }
                                        repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
                                    }
                                }
                            }
                        }
                    }
                    item(key = "episode-label", span = { GridItemSpan(maxLineSpan) }) { SectionHeading("选集", Modifier.padding(top = UiSpacing.sm)) }
                    if (viewModel.isFetching || viewModel.fetchErrorMessage != null || episodes.isEmpty()) {
                        item(key = "episode-status", span = { GridItemSpan(maxLineSpan) }) {
                            // Keep the focused resource at its current viewport position during a request.
                            Box(Modifier.fillMaxWidth().heightIn(min = viewportHeight)) {
                                when {
                                    viewModel.isFetching -> LoadingOverlay("加载剧集…", Modifier.fillMaxWidth().height(120.dp))
                                    viewModel.fetchErrorMessage != null -> ErrorMessage(
                                        message = viewModel.fetchErrorMessage!!,
                                        onRetry = {
                                            restoreRetryFocus = true
                                            viewModel.retryFetch()
                                        }, compact = true, focusRetry = !entryFocusRequested || restoreRetryFocus)
                                    else -> Text("暂无剧集")
                                }
                            }
                        }
                    } else {
                        itemsIndexed(episodes, key = { index, _ -> "episode-$index" }) { index, episode ->
                            EpisodeCard(episode.name.ifBlank { "第 ${index + 1} 集" }, index == selectedEpisode,
                                Modifier
                                    .then(if (index == restoredEpisode) Modifier.focusRequester(episodeFocus) else Modifier)
                                    .then(if (index == preferredEpisode) Modifier.focusRequester(episodeShortcutFocus) else Modifier)) {
                                onPlay(index)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DetailOverview(result: SearchResult, detail: FetchResponse?, poster: String?, fallback: String?,
    episode: EpisodeLink?, canPlay: Boolean, hasResumePosition: Boolean, recentUnavailable: Boolean,
    onPlay: () -> Unit, playFocus: FocusRequester, onResources: (() -> Unit)?, onEpisodes: (() -> Unit)?, modifier: Modifier) {
    Row(
        modifier.fillMaxWidth().padding(bottom = UiSpacing.sm),
        horizontalArrangement = Arrangement.spacedBy(UiSpacing.lg),
        verticalAlignment = Alignment.Top
    ) {
        val urls = listOfNotNull(poster, result.vodPic, fallback).mapNotNull(::normalizeCoverUrl).distinct()
        WorkPoster(
            workId = "source:${result.coverKey}",
            urls = urls,
            title = result.vodName,
            shape = MaterialTheme.shapes.large,
            modifier = Modifier.width(UiMetrics.posterWidth).height(UiMetrics.posterHeight),
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(UiSpacing.sm)) {
            val year = detail?.vodYear?.takeIf { it.isNotBlank() && it != "0" } ?: result.vodYear
            val metadata = listOf(year.takeUnless { it == "0" }.orEmpty(),
                detail?.typeName?.ifBlank { result.typeName } ?: result.typeName,
                detail?.vodArea.orEmpty()).filter { it.isNotBlank() }
            if (metadata.isNotEmpty()) Text(metadata.joinToString(" · "), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(UiSpacing.sm), verticalAlignment = Alignment.CenterVertically) {
                ActionButton(onClick = onPlay, enabled = canPlay,
                    height = UiMetrics.compactControlHeight,
                    colors = primaryActionColors(),
                    border = primaryActionBorder(),
                    contentPadding = PaddingValues(horizontal = UiSpacing.lg, vertical = 0.dp),
                    modifier = Modifier.padding(vertical = UiSpacing.sm).focusRequester(playFocus).onPreviewKeyEvent {
                        if (onResources != null && it.key == Key.DirectionDown && it.type == KeyEventType.KeyDown) {
                            onResources()
                            true
                        } else false
                    }) {
                    Icon(painterResource(R.drawable.player_play_arrow), contentDescription = null, modifier = Modifier.size(UiMetrics.iconSize))
                    Spacer(Modifier.width(UiSpacing.sm))
                    val action = if (hasResumePosition) "继续播放" else "播放"
                    Text(episode?.name?.takeIf { it.isNotBlank() }?.let { "$action · $it" } ?: action,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.width(UiMetrics.iconSize + UiSpacing.sm))
                }
                if (onEpisodes != null) ActionButton(onClick = onEpisodes) { Text("选集") }
                if (onResources != null) ActionButton(onClick = onResources) { Text("换源") }
            }
            Text("当前资源 · ${displaySourceName(result.site)}", color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (recentUnavailable) Text("找不到上次观看的剧集，可重新选源或选集。", color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (!detail?.vodContent.isNullOrBlank()) {
                Text(detail.vodContent, style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 4, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun ResourceChoice(title: String, selected: Boolean, modifier: Modifier = Modifier,
    loading: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    SelectionChip(selected = selected, onClick = onClick, enabled = enabled,
        focusedScale = UiMetrics.subtleFocusScale,
        modifier = modifier.fillMaxWidth().padding(vertical = ChoiceVerticalInset)
            .semantics { if (loading) stateDescription = "加载中" }) {
        Row(Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(UiSpacing.xs, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically) {
            Text(title, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center)
            if (loading) LoadingIndicator(Modifier.size(12.dp))
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun EpisodeCard(label: String, isSelected: Boolean, modifier: Modifier, onPlay: () -> Unit) {
    SelectionChip(selected = isSelected, onClick = onPlay,
        focusedScale = UiMetrics.subtleFocusScale,
        modifier = modifier.fillMaxWidth().padding(vertical = ChoiceVerticalInset)) {
        Text(label, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

private val ChoiceInset = UiSpacing.md
private val ChoiceGap = UiSpacing.compact
private val ChoiceVerticalInset = 2.dp

@OptIn(ExperimentalFoundationApi::class)
private class DetailFocusScroll(private val inset: Float) : BringIntoViewSpec {
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
        if (size + 2 * inset > containerSize) return super.calculateScrollDistance(offset, size, containerSize)
        return when {
            offset < inset -> offset - inset
            offset + size > containerSize - inset -> offset + size - containerSize + inset
            else -> 0f
        }
    }
}
