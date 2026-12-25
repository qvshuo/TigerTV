package art.anjing.tigertv.ui.home

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import art.anjing.tigertv.ui.components.CardFocusScroll
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import art.anjing.tigertv.ui.components.ErrorMessage
import art.anjing.tigertv.ui.components.LoadingOverlay
import art.anjing.tigertv.ui.components.ActionButton
import art.anjing.tigertv.ui.components.ScreenTitle
import art.anjing.tigertv.ui.components.SectionHeading
import art.anjing.tigertv.ui.components.ToolbarAction
import art.anjing.tigertv.ui.components.ToolbarTextAction
import art.anjing.tigertv.ui.components.UiMetrics
import art.anjing.tigertv.ui.components.UiSpacing
import art.anjing.tigertv.ui.components.SelectionChip
import art.anjing.tigertv.ui.components.TvTextInput
import art.anjing.tigertv.ui.components.primaryActionBorder
import art.anjing.tigertv.ui.components.primaryActionColors
import art.anjing.tigertv.R
import art.anjing.tigertv.domain.RecentPlayback
import art.anjing.tigertv.ui.requestFocusSafely
import art.anjing.tigertv.ui.viewmodel.TigerTVViewModel

@OptIn(ExperimentalTvMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun HomeScreen(viewModel: TigerTVViewModel, onSearch: () -> Unit, onSettings: () -> Unit, onResults: () -> Unit,
    onRecent: (RecentPlayback) -> Unit,
) {
    val searchFocus = remember { FocusRequester() }
    val libraryFocus = remember { FocusRequester() }
    val contentFocus = remember { FocusRequester() }
    val cardFocus = remember { FocusRequester() }
    val listState = rememberLazyListState()
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val active = lifecycle == Lifecycle.State.RESUMED && LocalWindowInfo.current.isWindowFocused
    var pendingFocus by rememberSaveable(stateSaver = PendingFocus.Saver) { mutableStateOf<PendingFocus>(PendingFocus.Initial) }

    val recent = viewModel.recentPlayback
    val desiredRecent = if (active) (pendingFocus as? PendingFocus.Recent)?.id else null

    LaunchedEffect(active, pendingFocus, viewModel.recentPlaybackLoaded, recent) {
        if (!active || pendingFocus != PendingFocus.Initial || !viewModel.recentPlaybackLoaded) return@LaunchedEffect
        pendingFocus = recent.firstOrNull()?.let { PendingFocus.Recent(it.workId) } ?: PendingFocus.Header
    }
    LaunchedEffect(active, pendingFocus, viewModel.libraryConfig) {
        if (!active || (pendingFocus != PendingFocus.Header && pendingFocus != PendingFocus.Library)) return@LaunchedEffect
        if (listState.firstVisibleItemIndex != 0) listState.scrollToItem(0)
        requestFocusSafely(if (pendingFocus == PendingFocus.Library && viewModel.libraryConfig != null) libraryFocus else searchFocus)
        pendingFocus = PendingFocus.None
    }
    DisposableEffect(viewModel) {
        onDispose { viewModel.cancelHotSearchWarmup() }
    }
    LaunchedEffect(Unit) {
        if (viewModel.hotSearches.isEmpty()) viewModel.loadHotSearches()
    }
    val desiredCard = if (active && viewModel.recentPlaybackLoaded && !viewModel.isLoadingHotSearches) {
        (pendingFocus as? PendingFocus.HotCard)?.id
    } else null
    val hotItems = viewModel.hotSearches
    LaunchedEffect(desiredCard, hotItems, recent.isNotEmpty()) {
        if (desiredCard == null) return@LaunchedEffect
        val index = hotItems.indexOfFirst { it.id == desiredCard }
        if (index >= 0) {
            val rowIndex = index / 5 + if (recent.isEmpty()) 2 else 3
            if (listState.layoutInfo.visibleItemsInfo.none { it.index == rowIndex }) {
                listState.scrollToItem(rowIndex)
                withTimeoutOrNull(2_000) {
                    snapshotFlow { listState.layoutInfo.visibleItemsInfo.any { it.index == rowIndex } }.first { it }
                }
            }
            requestFocusSafely(cardFocus)
        } else {
            requestFocusSafely(contentFocus)
        }
        pendingFocus = PendingFocus.None
    }

    CompositionLocalProvider(LocalBringIntoViewSpec provides CardFocusScroll) {
    LazyColumn(
        modifier = Modifier.fillMaxSize().onPreviewKeyEvent {
            if (it.type == KeyEventType.KeyDown && it.key in homeNavigationKeys) {
                pendingFocus = PendingFocus.None
            }
            false
        },
        state = listState,
        contentPadding = PaddingValues(horizontal = UiMetrics.pageHorizontalPadding, vertical = UiMetrics.pageVerticalPadding),
        verticalArrangement = Arrangement.spacedBy(UiMetrics.cardGap),
    ) {
        item("home-header") {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(UiSpacing.compact),
                verticalAlignment = Alignment.CenterVertically) {
                ScreenTitle(stringResource(R.string.app_name), Modifier.weight(1f))
                if (viewModel.libraryConfig != null) {
                    ToolbarTextAction("媒体库", {
                        pendingFocus = PendingFocus.Library
                        viewModel.browseLibrary()
                        onResults()
                    }, Modifier.focusRequester(libraryFocus))
                }
                ToolbarAction(Icons.Rounded.Search, "搜索", { pendingFocus = PendingFocus.Header; onSearch() },
                    Modifier.focusRequester(searchFocus).testTag("home-search"))
                ToolbarAction(Icons.Rounded.Settings, "设置", { pendingFocus = PendingFocus.None; onSettings() },
                    Modifier.testTag("home-settings"))
            }
        }
        if (recent.isNotEmpty()) {
            item("home-recent") {
                RecentPlaybackRow(recent, viewModel::workCover, viewModel::rememberRecentCover, desiredRecent, onFocusRestored = {
                    if (pendingFocus is PendingFocus.Recent) pendingFocus = PendingFocus.None
                }, onRemove = { item ->
                    val index = recent.indexOf(item)
                    val neighbor = recent.take(3).getOrNull(index + 1) ?: recent.getOrNull(index - 1)
                    pendingFocus = neighbor?.let { PendingFocus.Recent(it.workId) } ?: PendingFocus.Header
                    viewModel.removeRecent(item)
                }) {
                    pendingFocus = PendingFocus.Recent(it.workId)
                    onRecent(it)
                }
            }
        }
        if (viewModel.hotSearchCategories.isNotEmpty()) {
            item("hot-categories") {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(UiMetrics.cardGap)) {
                    SectionHeading("热门推荐")
                    LazyRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(UiSpacing.compact),
                        contentPadding = PaddingValues(horizontal = UiSpacing.sm, vertical = UiSpacing.sm)) {
                        items(viewModel.hotSearchCategories, key = { it.id }) { category ->
                            SelectionChip(selected = category.id == viewModel.selectedHotCategory, verticalPadding = UiSpacing.xs,
                                onClick = { viewModel.selectHotSearchCategory(category.id) },
                                modifier = Modifier
                                    .then(if (category.id == viewModel.selectedHotCategory) Modifier.focusRequester(contentFocus) else Modifier)) {
                                Text(category.name, maxLines = 1)
                            }
                        }
                    }
                }
            }
            if (hotItems.isEmpty()) {
                item("hot-status") {
                    if (viewModel.isLoadingHotSearches) {
                        LoadingOverlay("加载推荐…", Modifier.fillMaxWidth().height(72.dp))
                    } else {
                        ErrorMessage("推荐暂不可用", onRetry = viewModel::retryHotSearches, compact = true, focusRetry = false)
                    }
                }
            } else {
                hotSearchRows(hotItems, desiredCard, cardFocus) { item ->
                    viewModel.onKeywordChange(item.title)
                    if (viewModel.search()) {
                        pendingFocus = PendingFocus.HotCard(item.id)
                        onResults()
                    }
                }
            }
        }
    }
    }
}

private sealed interface PendingFocus {
    data object Initial : PendingFocus
    data object Header : PendingFocus
    data object Library : PendingFocus
    data object None : PendingFocus
    data class HotCard(val id: String) : PendingFocus
    data class Recent(val id: String) : PendingFocus

    companion object {
        val Saver: Saver<PendingFocus, List<String>> = Saver(
            save = { focus ->
                when (focus) {
                    Initial -> listOf("initial")
                    Header -> listOf("header")
                    Library -> listOf("library")
                    None -> listOf("none")
                    is HotCard -> listOf("hot", focus.id)
                    is Recent -> listOf("recent", focus.id)
                }
            },
            restore = { saved ->
                when (saved.firstOrNull()) {
                    "header" -> Header
                    "library" -> Library
                    "none" -> None
                    "hot" -> HotCard(saved.getOrElse(1) { "" })
                    "recent" -> Recent(saved.getOrElse(1) { "" })
                    else -> Initial
                }
            }
        )
    }
}

private val homeNavigationKeys = setOf(Key.DirectionUp, Key.DirectionDown, Key.DirectionLeft, Key.DirectionRight)

@Composable
internal fun SearchScreen(viewModel: TigerTVViewModel, onResults: () -> Unit) {
    val focus = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    val searchHistory by viewModel.searchHistory.collectAsState()
    val filter = viewModel.keyword.trim()
    val visibleHistory = remember(searchHistory, filter) {
        if (filter.isEmpty()) searchHistory else searchHistory.filter { it.contains(filter) }
    }
    fun isDuplicateSearch() = viewModel.isSearching && viewModel.keyword.trim() == viewModel.submittedKeyword
    fun search() { if (!isDuplicateSearch() && viewModel.search()) onResults() }
    LaunchedEffect(Unit) { requestFocusSafely(focus) }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())
        .padding(horizontal = UiMetrics.pageHorizontalPadding, vertical = UiMetrics.pageVerticalPadding),
        verticalArrangement = Arrangement.spacedBy(UiSpacing.md)) {
        ScreenTitle("搜索")
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(UiSpacing.md)) {
            TvTextInput(viewModel.keyword, viewModel::onKeywordChange, ::search, focus, Modifier.weight(1f),
                hint = stringResource(R.string.search_hint))
            ActionButton(
                onClick = ::search,
                enabled = filter.isNotEmpty() && !isDuplicateSearch(),
                colors = primaryActionColors(),
                border = primaryActionBorder(),
                modifier = Modifier.semantics { stateDescription = if (isDuplicateSearch()) "正在搜索…" else "" },
                contentPadding = PaddingValues(horizontal = UiSpacing.md, vertical = 0.dp),
            ) {
                Text(stringResource(R.string.search_button), style = MaterialTheme.typography.titleMedium)
            }
        }
        viewModel.configErrorMessage?.let { error ->
            ErrorMessage(error, onRetry = viewModel::retryLoadConfig, compact = true, focusRetry = false)
        }
        if (visibleHistory.isNotEmpty()) {
            SearchHistoryRow(visibleHistory,
                onSelect = { viewModel.onKeywordChange(it); search() },
                onRemove = {
                    viewModel.removeHistory(it)
                    if (visibleHistory.size == 1) scope.launch { requestFocusSafely(focus) }
                },
                onClear = {
                    viewModel.clearHistory()
                    scope.launch { requestFocusSafely(focus) }
                })
        }
    }
}
