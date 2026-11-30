package art.anjing.tigertv.ui.player

import android.app.Activity
import android.os.SystemClock
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import androidx.tv.material3.Icon
import art.anjing.tigertv.core.normalizeUrl
import art.anjing.tigertv.domain.displaySourceName
import art.anjing.tigertv.ui.components.UiMetrics
import art.anjing.tigertv.ui.components.LoadingOverlay
import art.anjing.tigertv.ui.requestFocusSafely
import art.anjing.tigertv.ui.viewmodel.TigerTVViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(
    viewModel: TigerTVViewModel,
    onSettings: () -> Unit = {},
    onExitCleanup: () -> Unit = viewModel::clearPlayback,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val lifecycleState by lifecycleOwner.lifecycle.currentStateFlow.collectAsState()
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    val activity = context as? Activity
    val controller = remember { Media3Controller(context) }
    val snapshot = controller.snapshot
    val url = viewModel.playbackUrl
    val playbackError = viewModel.playbackErrorMessage
    val blocked = playbackError != null || url == null
    var controls by remember { mutableStateOf(PlaybackControlsState()) }
    var focusArea by remember { mutableStateOf(PlayerFocusArea.Surface) }
    var focusRequest by remember { mutableStateOf(PlayerFocusArea.Surface to 0) }
    var consumedCenter by remember { mutableStateOf(false) }
    var showBuffering by remember { mutableStateOf(false) }
    var exiting by remember { mutableStateOf(false) }
    val danmakuScope = rememberCoroutineScope()
    val preferences = remember(context) { DanmakuPreferences(context) }
    val playbackPreferences = remember { PlaybackPreferences(context) }
    var automaticOptions by remember { mutableStateOf<AutomaticPlaybackOptions?>(null) }
    val inheritedOptions = automaticOptions?.takeIf { it.revision == viewModel.playbackRevision }
    var configuredServer by remember(preferences) { mutableStateOf(preferences.server) }
    DisposableEffect(preferences) {
        val unsubscribe = preferences.observeServer { configuredServer = it }
        onDispose { unsubscribe() }
    }
    val session = viewModel.playbackSession
    val workTitle = viewModel.fetchResponse?.vodName.orEmpty().ifBlank { viewModel.selectedResult?.vodName.orEmpty() }
    val workYear = viewModel.fetchResponse?.vodYear.orEmpty().takeIf { it.toIntOrNull() in 1900..2099 }
        ?: viewModel.selectedResult?.vodYear.orEmpty()
    val episodePreferences = remember(preferences, session?.copy(positionMillis = 0, revision = 0)) {
        preferences.forEpisode(session)
    }
    val danmakuState = remember(episodePreferences, viewModel.playbackRevision) {
        DanmakuState(danmakuScope, viewModel::danmakuClient, inheritedOptions?.danmakuEnabled ?: episodePreferences.enabled,
            rememberTitle = episodePreferences::rememberTitle,
            preferredTitle = episodePreferences::preferredTitle,
            workYear = workYear, episodeLabel = session?.episode.orEmpty(),
            rememberEpisode = episodePreferences::rememberEpisode,
            preferredEpisode = episodePreferences::preferredEpisode)
    }
    DisposableEffect(danmakuState) { onDispose { danmakuState.close() } }
    LaunchedEffect(danmakuState, danmakuState.enabled, configuredServer) {
        danmakuState.configure(configuredServer)
        if (danmakuState.enabled && !danmakuState.hasComments && !danmakuState.busy &&
            configuredServer.isNotBlank() && workTitle.isNotBlank()) {
            danmakuState.search(workTitle)
        }
    }
    val surfaceFocus = remember { FocusRequester() }
    val timelineFocus = remember { FocusRequester() }
    val playFocus = remember { FocusRequester() }
    val speedFocus = remember { FocusRequester() }
    val danmakuFocus = remember { FocusRequester() }
    val danmakuOptionFocus = remember { FocusRequester() }
    val speedOptionFocus = remember { FocusRequester() }
    fun requestFocus(area: PlayerFocusArea) { focusRequest = area to (focusRequest.second + 1) }
    fun interact() { controls = controls.show(SystemClock.elapsedRealtime()) }
    fun showControls(area: PlayerFocusArea) {
        controller.refresh()
        interact()
        requestFocus(area)
    }
    fun hideControls() { controls = controls.hide(); requestFocus(PlayerFocusArea.Surface) }
    fun finishSeek(commit: Boolean) {
        val seek = controls.seek ?: return
        controls = controls.finishSeek(SystemClock.elapsedRealtime())
        if (commit) controller.seekTo(seek.targetMillis)
        if (seek.wasPlaying) controller.play() else controller.pause()
    }
    fun exitPlayer() {
        if (exiting) return
        exiting = true
        finishSeek(false)
        controller.pause()
        onBack()
    }
    fun switchEpisode(offset: Int) {
        val index = viewModel.selectedEpisodeIndex + offset
        if (index !in viewModel.episodes.indices) return
        finishSeek(false)
        controller.unload()
        controls = PlaybackControlsState()
        viewModel.selectEpisode(index)
    }
    fun togglePlayback() {
        if (controls.seek != null) {
            finishSeek(true)
        } else {
            controller.togglePlayback()
            controls = controls.returnToControls(SystemClock.elapsedRealtime())
        }
        showControls(PlayerFocusArea.Actions)
    }
    fun handleBack() {
        val transition = controls.back(SystemClock.elapsedRealtime(), blocked)
        if (transition.exitPlayer) {
            exitPlayer()
            return
        }
        controls = transition.state
        transition.cancelledSeek?.let { seek ->
            if (seek.wasPlaying) controller.play() else controller.pause()
        }
        transition.focusArea?.let { area ->
            if (controls.visible) controller.refresh()
            requestFocus(area)
        }
    }

    BackHandler { handleBack() }
    LaunchedEffect(windowFocused) {
        if (!windowFocused) finishSeek(false)
    }
    LaunchedEffect(focusRequest, blocked, playbackError, controls.overlay, windowFocused, lifecycleState) {
        if (!windowFocused || lifecycleState != Lifecycle.State.RESUMED) return@LaunchedEffect
        if (blocked) {
            requestFocusSafely(surfaceFocus)
            return@LaunchedEffect
        }
        when (controls.overlay) {
            PlayerOverlay.Hidden -> requestFocusSafely(surfaceFocus)
            PlayerOverlay.SpeedMenu -> requestFocusSafely(speedOptionFocus)
            PlayerOverlay.DanmakuQuickMenu -> requestFocusSafely(danmakuOptionFocus)
            PlayerOverlay.DanmakuPicker -> Unit
            PlayerOverlay.Controls, is PlayerOverlay.Seeking -> when (focusRequest.first) {
                PlayerFocusArea.Timeline -> requestFocusSafely(timelineFocus)
                PlayerFocusArea.SpeedButton -> requestFocusSafely(speedFocus)
                PlayerFocusArea.Danmaku -> requestFocusSafely(danmakuFocus)
                PlayerFocusArea.Actions -> requestFocusSafely(playFocus)
                PlayerFocusArea.Surface, PlayerFocusArea.Speed, PlayerFocusArea.DanmakuOption -> requestFocusSafely(surfaceFocus)
            }
        }
    }
    LaunchedEffect(snapshot.buffering, blocked) {
        showBuffering = false
        if (snapshot.buffering && !blocked) { delay(500); showBuffering = true }
    }
    LaunchedEffect(url, viewModel.playbackRevision) {
        controls = PlaybackControlsState()
        consumedCenter = false
        requestFocus(PlayerFocusArea.Surface)
    }
    // A seek can change readiness while paused; it must not restore focus over navigation.
    LaunchedEffect(snapshot.playWhenReady, blocked) {
        if (!snapshot.playWhenReady && snapshot.ready && !blocked && controls.seek == null && !controls.danmakuPickerOpen) {
            showControls(PlayerFocusArea.Actions)
        }
    }
    LaunchedEffect(snapshot.ended) {
        if (!snapshot.ended || blocked || exiting || controls.seek != null) return@LaunchedEffect
        if (playbackPreferences.autoNext && viewModel.selectedEpisodeIndex in 0 until viewModel.episodes.lastIndex) {
            switchEpisode(1)
            automaticOptions = AutomaticPlaybackOptions(viewModel.playbackRevision, danmakuState.enabled)
        } else showControls(PlayerFocusArea.Actions)
    }
    LaunchedEffect(controls.lastInteractionMillis, controls.overlay, snapshot.playWhenReady, blocked) {
        if (!blocked && controls.overlay == PlayerOverlay.Controls && snapshot.playWhenReady) {
            val remaining = (5_000 - (SystemClock.elapsedRealtime() - controls.lastInteractionMillis)).coerceAtLeast(0)
            delay(remaining)
            if (controls.shouldAutoHide(SystemClock.elapsedRealtime(), controller.snapshot.playWhenReady)) hideControls()
        }
    }

    DisposableEffect(Unit) {
        activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            controller.close()
            if (exiting) onExitCleanup()
        }
    }
    DisposableEffect(url, viewModel.playbackRevision) {
        val session = viewModel.playbackSession
        if (url != null && session != null) {
            val title = listOfNotNull(viewModel.fetchResponse?.vodName, session.episode).joinToString(" · ")
            controller.load(url, session.positionMillis, title,
                onStarted = { viewModel.playbackDidStart(session) },
                onPosition = { viewModel.savePlaybackPosition(session, it, controller.playbackProgressPercent(it)) },
                onError = viewModel::setPlaybackError,
                filterAds = playbackPreferences.filterAds,
                speed = playbackPreferences.speed(session.workId))
            controller.play()
        }
        onDispose { controller.unload() }
    }
    LaunchedEffect(controller, controls.visible, blocked, lifecycleState) {
        if (!controls.visible || blocked || !lifecycleState.isAtLeast(Lifecycle.State.RESUMED)) return@LaunchedEffect
        while (true) {
            controller.refresh()
            delay(250)
        }
    }
    LaunchedEffect(controller, lifecycleState) {
        if (!lifecycleState.isAtLeast(Lifecycle.State.RESUMED)) return@LaunchedEffect
        var preheatedRevision = -1
        while (true) {
            delay(5_000)
            controller.savePosition()
            val currentSnapshot = controller.snapshot
            if (preheatedRevision != viewModel.playbackRevision &&
                playbackPreferences.autoNext &&
                !currentSnapshot.ended &&
                currentSnapshot.durationMillis > 0 &&
                (currentSnapshot.durationMillis - currentSnapshot.positionMillis) <= 30_000L
            ) {
                preheatedRevision = viewModel.playbackRevision
                val nextUrl = viewModel.episodes.getOrNull(viewModel.selectedEpisodeIndex + 1)?.url
                val nextUri = nextUrl?.let { normalizeUrl(it).toUri() }
                if (nextUri != null && mayFilterHls(nextUri)) {
                    launch(Dispatchers.IO) {
                        HlsPlaylistCache.prefetch(nextUri, playbackPreferences.filterAds)
                            ?.firstSegmentUri
                            ?.let { HlsSegmentPrefetch.warmSegment(it) }
                    }
                }
            }
        }
    }
    LaunchedEffect(danmakuState.hasComments, danmakuState.enabled, viewModel.playbackRevision) {
        if (!danmakuState.hasComments || !danmakuState.enabled || !playbackPreferences.autoNext) return@LaunchedEffect
        val nextEpisode = viewModel.episodes.getOrNull(viewModel.selectedEpisodeIndex + 1) ?: return@LaunchedEffect
        delay(5_000)
        danmakuState.prefetchNext(nextEpisode.name)
    }
    val cancelSeekOnBackground by rememberUpdatedState({ finishSeek(false) })
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> { cancelSeekOnBackground(); controller.onBackground() }
                Lifecycle.Event.ON_RESUME -> controller.onForeground()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Box(Modifier.fillMaxSize().background(Color.Black).onPreviewKeyEvent { event ->
        val key = event.nativeKeyEvent
        val code = key.keyCode
        val down = key.action == KeyEvent.ACTION_DOWN
        if (code == KeyEvent.KEYCODE_BACK) {
            if (!down && !key.isCanceled) handleBack()
            return@onPreviewKeyEvent true
        }
        val center = code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER
        if (center && !down && consumedCenter) {
            consumedCenter = false
            return@onPreviewKeyEvent true
        }
        if (blocked) return@onPreviewKeyEvent false
        if (down && controls.visible) controls = controls.show(SystemClock.elapsedRealtime())
        val seekDirection = when (code) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> -1
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> 1
            else -> 0
        }
        val dedicatedSeek = code == KeyEvent.KEYCODE_MEDIA_REWIND || code == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
        if (seekDirection != 0 && controls.allowsDirectSeek(focusArea, dedicatedSeek)) {
            if (!down) {
                if (controls.seek?.keyCode == code) finishSeek(!key.isCanceled)
            } else {
                if (controls.speedMenuOpen || controls.danmakuQuickOpen) controls = controls.returnToControls(SystemClock.elapsedRealtime())
                if (!controls.visible || focusArea != PlayerFocusArea.Timeline) showControls(PlayerFocusArea.Timeline)
                controller.refresh()
                val current = controller.snapshot
                if (current.seekable) {
                    controls = controls.adjustSeek(seekDirection, current.positionMillis, current.durationMillis,
                        current.playWhenReady, code, SystemClock.elapsedRealtime(), key.repeatCount > 0)
                    if (key.repeatCount > 0 && controller.player.playWhenReady) controller.pause()
                }
            }
            return@onPreviewKeyEvent true
        }
        if (center && (!controls.visible || focusArea == PlayerFocusArea.Surface || focusArea == PlayerFocusArea.Timeline)) {
            if (down && key.repeatCount == 0) { consumedCenter = true; togglePlayback() }
            return@onPreviewKeyEvent true
        }
        when (code) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                if (down && key.repeatCount == 0) {
                    finishSeek(false)
                    if (controls.speedMenuOpen || controls.danmakuQuickOpen) controls = controls.returnToControls(SystemClock.elapsedRealtime())
                    when (code) {
                        KeyEvent.KEYCODE_MEDIA_PLAY -> { if (snapshot.ended) controller.togglePlayback() else controller.play() }
                        KeyEvent.KEYCODE_MEDIA_PAUSE -> controller.pause()
                        else -> controller.togglePlayback()
                    }
                    showControls(PlayerFocusArea.Actions)
                }
                true
            }
            KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                if (down && key.repeatCount == 0) switchEpisode(if (code == KeyEvent.KEYCODE_MEDIA_NEXT) 1 else -1)
                true
            }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (down && (!controls.visible || focusArea == PlayerFocusArea.Surface)) {
                    showControls(PlayerFocusArea.Timeline)
                    true
                } else false
            }
            else -> false
        }
    }.focusRequester(surfaceFocus).onFocusChanged {
        if (it.isFocused) focusArea = PlayerFocusArea.Surface
    }.focusable()) {
        AndroidView(factory = { ctx ->
            PlayerView(ctx).apply {
                player = controller.player
                useController = false
                isFocusable = false
                isFocusableInTouchMode = false
                descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            }
        }, onRelease = { it.player = null }, modifier = Modifier.fillMaxSize())

        key(url, viewModel.playbackRevision) {
            if (!blocked) DanmakuPlayback(controller, danmakuState, workTitle, controls.danmakuPickerOpen,
                onClose = {
                    controls = controls.closeDanmakuPicker(SystemClock.elapsedRealtime())
                    showControls(PlayerFocusArea.Danmaku)
                },
                onSettings = {
                    controls = controls.closeDanmakuPicker(SystemClock.elapsedRealtime())
                    showControls(PlayerFocusArea.Danmaku)
                    onSettings()
                })
        }
        if (!blocked && controls.visible) {
            val episode = viewModel.episodes.getOrNull(viewModel.selectedEpisodeIndex)
            PlaybackControls(
                title = listOfNotNull(viewModel.fetchResponse?.vodName, episode?.name).joinToString(" · "),
                resource = displaySourceName(viewModel.selectedResult?.site.orEmpty()),
                snapshot = snapshot, controls = controls, timelineFocus = timelineFocus, playFocus = playFocus,
                speedFocus = speedFocus, speedOptionFocus = speedOptionFocus, danmakuFocus = danmakuFocus,
                danmakuOptionFocus = danmakuOptionFocus, danmakuEnabled = danmakuState.enabled,
                onDanmakuMenu = {
                    finishSeek(false)
                    controls = controls.toggleDanmakuQuick(SystemClock.elapsedRealtime())
                    requestFocus(if (controls.danmakuQuickOpen) PlayerFocusArea.DanmakuOption else PlayerFocusArea.Danmaku)
                },
                onDanmakuAction = { action ->
                    when (action) {
                        DanmakuAction.Choose -> {
                            danmakuState.showCurrentChoice()
                            controls = controls.openDanmakuPicker(SystemClock.elapsedRealtime())
                        }
                        DanmakuAction.Toggle -> {
                            danmakuState.toggleEnabled()
                            episodePreferences.enabled = danmakuState.enabled
                            controls = controls.returnToControls(SystemClock.elapsedRealtime())
                            requestFocus(PlayerFocusArea.Danmaku)
                        }
                    }
                },
                canPrevious = viewModel.selectedEpisodeIndex > 0,
                canNext = viewModel.selectedEpisodeIndex in 0 until viewModel.episodes.lastIndex,
                onFocus = { focusArea = it }, onPrevious = { switchEpisode(-1) }, onNext = { switchEpisode(1) },
                onTogglePlayback = ::togglePlayback,
                onSpeedMenu = {
                    finishSeek(false)
                    controls = controls.toggleSpeedMenu(SystemClock.elapsedRealtime())
                    requestFocus(if (controls.speedMenuOpen) PlayerFocusArea.Speed else PlayerFocusArea.SpeedButton)
                },
                onSpeed = {
                    controller.setSpeed(it)
                    session?.let { session -> playbackPreferences.saveSpeed(session.workId, it) }
                    controls = controls.returnToControls(SystemClock.elapsedRealtime())
                    requestFocus(PlayerFocusArea.SpeedButton)
                }, onSeekTo = { controller.seekTo(it); interact() }
            )
        }
        if (showBuffering) {
            LoadingOverlay("缓冲中…")
        }
        playbackError?.let { error ->
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.9f))
                .padding(horizontal = UiMetrics.pageHorizontalPadding, vertical = UiMetrics.pageVerticalPadding),
                contentAlignment = Alignment.Center) {
                Text(error, style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center)
            }
        }
    }
}

private data class AutomaticPlaybackOptions(val revision: Int, val danmakuEnabled: Boolean)
