package art.anjing.tigertv.ui.detail

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.ui.window.Dialog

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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.tv.material3.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import art.anjing.tigertv.domain.EpisodeLink
import art.anjing.tigertv.domain.FetchResponse
import art.anjing.tigertv.domain.SearchResult
import art.anjing.tigertv.domain.displaySourceName
import art.anjing.tigertv.ui.components.UiSpacing
import art.anjing.tigertv.ui.components.UiMetrics
import art.anjing.tigertv.ui.components.ScreenTitle
import art.anjing.tigertv.ui.components.SectionHeading
import art.anjing.tigertv.ui.components.SelectionChip
import art.anjing.tigertv.ui.components.EpisodeCard
import art.anjing.tigertv.ui.components.EmptyState
import art.anjing.tigertv.ui.components.ErrorMessage
import art.anjing.tigertv.ui.components.ActionButton
import art.anjing.tigertv.ui.components.primaryActionBorder
import art.anjing.tigertv.ui.components.primaryActionColors
import art.anjing.tigertv.ui.components.LoadingIndicator
import art.anjing.tigertv.ui.components.LoadingOverlay
import art.anjing.tigertv.ui.components.WorkPoster
import art.anjing.tigertv.ui.requestFocusSafely
import art.anjing.tigertv.ui.viewmodel.TigerTVViewModel
import art.anjing.tigertv.data.normalizeCoverUrl

private data class SourceViewport(val index: Int, val offset: Int, val overviewHeight: Int)

@OptIn(ExperimentalTvMaterial3Api::class, ExperimentalFoundationApi::class)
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
    LaunchedEffect(response?.site, response?.vodId, currentEpisode?.url) {
        viewModel.syncDetailWarmup(currentEpisode?.url)
    }
    val overviewDetail = viewModel.detailPreview
    val focusSource = result?.takeUnless(::isEmpty) ?: sources.firstOrNull { !isEmpty(it) }
    val gridState = rememberLazyGridState()
    val scope = rememberCoroutineScope()
    val playFocus = remember { FocusRequester() }
    val sourceFocus = remember { FocusRequester() }
    val episodeFocus = remember { FocusRequester() }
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
            if (gridState.layoutInfo.visibleItemsInfo.none { it.key == itemKey }) {
                gridState.scrollToItem(3 + restoredEpisode)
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
                    verticalArrangement = Arrangement.spacedBy(UiSpacing.xs)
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
                                } else null, modifier = Modifier.heightIn(min = minimumHeight))
                        }
                    }
                    item(key = "sources", span = { GridItemSpan(maxLineSpan) }) {
                        val counts = remember(sources) { sources.groupingBy { it.site }.eachCount() }
                        Column(verticalArrangement = Arrangement.spacedBy(UiSpacing.xs)) {
                            SectionHeading("资源", Modifier.padding(top = UiSpacing.sm))
                            SourceRows(sources) { source ->
                                key(source.resourceId) {
                                    val active = source.resourceId == result?.resourceId
                                    val busy = active && viewModel.isFetching
                                    val label = displaySourceName(source.site)
                                    val title = when {
                                        source.ambiguousSiteName -> "$label · ${source.siteId} · ${source.vodId}"
                                        counts.getValue(source.site) > 1 -> "$label · ${source.vodId}"
                                        else -> label
                                    }
                                    ResourceChoice(title, active, loading = busy, enabled = !isEmpty(source),
                                        modifier = Modifier.weight(1f).then(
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
                                    else -> EmptyState("暂无剧集", centered = false)
                                }
                            }
                        }
                    } else {
                        itemsIndexed(episodes, key = { index, _ -> "episode-$index" }) { index, episode ->
                            EpisodeCard(episode.name.ifBlank { "第 ${index + 1} 集" }, index == selectedEpisode,
                                if (index == restoredEpisode) Modifier.focusRequester(episodeFocus) else Modifier) {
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
    onPlay: () -> Unit, playFocus: FocusRequester, onResources: (() -> Unit)?, modifier: Modifier) {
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
            val synopsis = detail?.vodContent.orEmpty()
            var truncated by remember(synopsis) { mutableStateOf(false) }
            var showSynopsis by remember(synopsis) { mutableStateOf(false) }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(UiSpacing.md)) {
                ActionButton(onClick = onPlay, enabled = canPlay,
                    height = UiMetrics.compactControlHeight,
                    colors = primaryActionColors(),
                    border = primaryActionBorder(),
                    contentPadding = PaddingValues(horizontal = UiSpacing.lg, vertical = 0.dp),
                    modifier = Modifier.weight(1f, fill = false).padding(vertical = UiSpacing.sm).focusRequester(playFocus).onPreviewKeyEvent {
                        if (onResources != null && it.key == Key.DirectionDown && it.type == KeyEventType.KeyDown) {
                            onResources()
                            true
                        } else false
                    }) {
                    Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(UiMetrics.iconSize))
                    Spacer(Modifier.width(UiSpacing.sm))
                    val action = if (hasResumePosition) "继续播放" else "播放"
                    Text(episode?.name?.takeIf { it.isNotBlank() }?.let { "$action · $it" } ?: action,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                }
                if (truncated) {
                    ActionButton(onClick = { showSynopsis = true }, height = UiMetrics.compactControlHeight) { Text("简介") }
                }
            }
            if (showSynopsis) SynopsisDialog(synopsis) { showSynopsis = false }
            if (recentUnavailable) Text("找不到上次观看的剧集，可重新选源或选集。", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (synopsis.isNotBlank()) {
                Text(synopsis, onTextLayout = { truncated = it.hasVisualOverflow }, style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 4, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun SynopsisDialog(text: String, onClose: () -> Unit) {
    Dialog(onDismissRequest = onClose) {
        val scroll = rememberScrollState()
        val close = remember { FocusRequester() }
        val scope = rememberCoroutineScope()
        LaunchedEffect(Unit) { requestFocusSafely(close) }
        Surface(shape = MaterialTheme.shapes.extraLarge) {
            Column(Modifier.padding(UiMetrics.dialogPadding), verticalArrangement = Arrangement.spacedBy(UiSpacing.md)) {
                SectionHeading("简介")
                Text(text, style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.weight(1f, fill = false).verticalScroll(scroll))
                ActionButton(onClick = onClose, height = UiMetrics.compactControlHeight,
                    modifier = Modifier.focusRequester(close).onPreviewKeyEvent {
                        if (it.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        val direction = when (it.key) {
                            Key.DirectionUp -> -1
                            Key.DirectionDown -> 1
                            else -> return@onPreviewKeyEvent false
                        }
                        scope.launch { scroll.scrollBy(direction * scroll.viewportSize * 0.8f) }
                        true
                    }) { Text("关闭") }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun ResourceChoice(title: String, selected: Boolean, modifier: Modifier = Modifier,
    loading: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    SelectionChip(selected = selected, onClick = onClick, enabled = enabled,
        focusedScale = UiMetrics.choiceFocusScale,
        modifier = modifier.fillMaxWidth().padding(horizontal = UiSpacing.xs, vertical = UiSpacing.xs)
            .semantics { if (loading) stateDescription = "加载中" }) {
        Row(Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(UiSpacing.xs, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically) {
            Text(title, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center)
            if (loading) LoadingIndicator(Modifier.size(12.dp))
        }
    }
}

@Composable
private fun SourceRows(items: List<SearchResult>, content: @Composable RowScope.(SearchResult) -> Unit) {
    val columns = 6
    items.chunked(columns).forEach { row ->
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(ChoiceGap)) {
            row.forEach { item -> content(item) }
            repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }
}

private val ChoiceInset = UiSpacing.md
private val ChoiceGap = UiSpacing.xs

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
