package art.anjing.tigertv.ui.results


import art.anjing.tigertv.ui.components.MediaCard
import art.anjing.tigertv.ui.components.TvTextInput
import art.anjing.tigertv.ui.components.MediaCardDetails
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Search
import androidx.compose.ui.res.stringResource
import androidx.tv.material3.ExperimentalTvMaterial3Api
import art.anjing.tigertv.R
import art.anjing.tigertv.domain.VideoWork
import art.anjing.tigertv.domain.SearchResult
import art.anjing.tigertv.ui.components.WorkPoster
import art.anjing.tigertv.ui.components.ScreenTitle
import art.anjing.tigertv.ui.components.ToolbarAction
import art.anjing.tigertv.ui.components.UiMetrics
import art.anjing.tigertv.ui.components.UiSpacing
import art.anjing.tigertv.ui.components.CardFocusScroll
import art.anjing.tigertv.ui.components.EmptyState
import art.anjing.tigertv.ui.components.ErrorMessage
import art.anjing.tigertv.ui.components.LoadingIndicator
import art.anjing.tigertv.ui.components.LoadingOverlay
import art.anjing.tigertv.ui.requestFocusSafely
import art.anjing.tigertv.ui.viewmodel.TigerTVViewModel
import art.anjing.tigertv.data.normalizeCoverUrl

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun ResultsScreen(
    viewModel: TigerTVViewModel,
    onBack: () -> Unit,
    onSearch: () -> Unit,
    onSelectResult: (VideoWork) -> Unit
) {
    BackHandler(onBack = onBack)
    val searchFocus = remember { FocusRequester() }
    val filterFocus = remember { FocusRequester() }
    var headerFocused by remember { mutableStateOf(false) }
    val libraryLoading = viewModel.isLibraryBrowse && viewModel.isRefreshingLibrary && viewModel.works.isEmpty()
    val isEmptyResult = !viewModel.isSearching && !libraryLoading && viewModel.searchErrorMessage == null && viewModel.works.isEmpty() && viewModel.hasResultsSession
    LaunchedEffect(isEmptyResult) {
        if (isEmptyResult && !headerFocused) requestFocusSafely(if (viewModel.isLibraryBrowse) filterFocus else searchFocus)
    }
    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = UiMetrics.pageHorizontalPadding, vertical = UiMetrics.pageVerticalPadding)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().onFocusChanged { headerFocused = it.hasFocus }.focusGroup(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(UiSpacing.md)
            ) {
                ScreenTitle(if (viewModel.isLibraryBrowse) "媒体库" else "“${viewModel.submittedKeyword}”的搜索结果", Modifier.weight(1f))
                if (viewModel.isSearching && viewModel.works.isNotEmpty()) {
                    LoadingIndicator(Modifier.size(UiMetrics.compactLoadingIndicator))
                }
                if (viewModel.isLibraryBrowse) {
                    TvTextInput(viewModel.submittedKeyword, viewModel::filterLibrary, {}, filterFocus,
                        Modifier.weight(1f), hint = "筛选媒体库", height = UiMetrics.compactControlHeight)
                }
                ToolbarAction(Icons.Rounded.Search, "搜索", onSearch, Modifier.focusRequester(searchFocus))
            }
            Spacer(modifier = Modifier.height(UiSpacing.compact))
            when {
                !viewModel.hasResultsSession -> Unit
                libraryLoading -> LoadingOverlay("正在更新媒体库…", Modifier.fillMaxSize())
                viewModel.isSearching && viewModel.works.isEmpty() -> LoadingOverlay("正在搜索…", Modifier.fillMaxSize())
                viewModel.searchErrorMessage != null -> ErrorMessage(
                    message = viewModel.searchErrorMessage!!,
                    onRetry = { viewModel.retrySearch() }, focusRetry = !headerFocused
                )
                viewModel.works.isEmpty() -> EmptyState(
                    if (viewModel.isLibraryBrowse && viewModel.submittedKeyword.isBlank()) "媒体库为空" else stringResource(R.string.error_no_results)
                )
                else -> ResultsGrid(
                    works = viewModel.works,
                    keepHeaderFocus = viewModel.isLibraryBrowse && headerFocused,
                    viewModel = viewModel,
                    restoreWorkId = viewModel.detail.returnWorkId,
                    onFocusRestored = viewModel.detail::clearReturnWork,
                    coverFallbacks = viewModel.coverFallbacks,
                    onLoadCoverFallback = viewModel::loadCoverFallbackIfPossible,
                    onSelectResult = onSelectResult,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
private fun ResultsGrid(
    works: List<VideoWork>,
    viewModel: TigerTVViewModel,
    keepHeaderFocus: Boolean,
    restoreWorkId: String?,
    onFocusRestored: () -> Unit,
    coverFallbacks: Map<String, String>,
    onLoadCoverFallback: (VideoWork) -> Unit,
    onSelectResult: (VideoWork) -> Unit,
    modifier: Modifier = Modifier,
) {
    val focusIndex = if (restoreWorkId == null) 0 else works.indexOfFirst {
        it.id == restoreWorkId || viewModel.cardKey(it) == restoreWorkId
    }.coerceAtLeast(0)
    val focusWorkId = viewModel.cardKey(works[focusIndex])
    var initialFocusDone by remember { mutableStateOf(false) }
    val cardFocusRequester = remember { FocusRequester() }
    val gridState = rememberLazyGridState(initialFirstVisibleItemIndex = focusIndex)
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()

    // Navigation must finish and the restored card must attach before requesting focus.
    LaunchedEffect(lifecycleState, restoreWorkId, keepHeaderFocus, focusWorkId) {
        if (lifecycleState != Lifecycle.State.RESUMED) return@LaunchedEffect
        if (keepHeaderFocus) {
            initialFocusDone = true
            return@LaunchedEffect
        }
        val filtering = viewModel.isLibraryBrowse && viewModel.submittedKeyword.isNotEmpty()
        if (restoreWorkId == null && (initialFocusDone || filtering)) return@LaunchedEffect
        if (gridState.layoutInfo.visibleItemsInfo.none { it.key == focusWorkId }) {
            gridState.scrollToItem(focusIndex)
        }
        val visible = withTimeoutOrNull(2_000) {
            snapshotFlow { gridState.layoutInfo.visibleItemsInfo.any { it.key == focusWorkId } }.first { it }
        } == true
        if (visible) requestFocusSafely(cardFocusRequester)
        initialFocusDone = true
        if (restoreWorkId != null) onFocusRestored()
    }

    CompositionLocalProvider(LocalBringIntoViewSpec provides CardFocusScroll) {
        LazyVerticalGrid(
            state = gridState,
            columns = GridCells.Fixed(5),
            modifier = modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = UiMetrics.cardGridHorizontalPadding, vertical = UiMetrics.cardGridVerticalPadding),
            horizontalArrangement = Arrangement.spacedBy(UiMetrics.cardGap),
            verticalArrangement = Arrangement.spacedBy(UiMetrics.cardGap)
        ) {
            itemsIndexed(works, key = { _, work -> viewModel.cardKey(work) }) { _, work ->
                WorkCard(
                    work = work,
                    result = viewModel.cardSource(work),
                    workCover = viewModel::workCover,
                    onPosterShown = viewModel::rememberWorkCover,
                    coverFallbacks = coverFallbacks,
                    onLoadCoverFallback = onLoadCoverFallback,
                    onSelectResult = onSelectResult,
                    modifier = if (viewModel.cardKey(work) == focusWorkId) Modifier.focusRequester(cardFocusRequester) else Modifier
                )
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun WorkCard(
    work: VideoWork,
    result: SearchResult,
    workCover: (String) -> String?,
    onPosterShown: (String, String) -> Unit,
    coverFallbacks: Map<String, String>,
    onLoadCoverFallback: (VideoWork) -> Unit,
    onSelectResult: (VideoWork) -> Unit,
    modifier: Modifier = Modifier
) {
    LaunchedEffect(work.sources) { onLoadCoverFallback(work) }
    val urls by remember(work.id, result.resourceId.key, work.sources, workCover, coverFallbacks) {
        derivedStateOf {
            (listOfNotNull(workCover(work.id)) + (listOf(result) + work.orderedSources).flatMap { source ->
                listOfNotNull(normalizeCoverUrl(source.vodPic), normalizeCoverUrl(coverFallbacks[source.resourceId.key].orEmpty()))
            }).distinct()
        }
    }
    MediaCard(onClick = { onSelectResult(work) }, modifier = modifier) {
        WorkPoster(
            workId = work.id,
            urls = urls,
            onShown = { onPosterShown(work.id, it) },
            title = result.vodName,
            modifier = Modifier.fillMaxWidth().aspectRatio(UiMetrics.posterAspectRatio)
        )
        MediaCardDetails(result.vodName, result.vodYear, "${work.sources.size} 个资源", result.vodRemarks)
    }
}
