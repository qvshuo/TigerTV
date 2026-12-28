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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.ui.Alignment
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.MaterialTheme
import art.anjing.tigertv.domain.NextEpisode
import art.anjing.tigertv.ui.viewmodel.PlaybackSession.NextLookup
import art.anjing.tigertv.ui.theme.FloatingPanel
import art.anjing.tigertv.ui.components.EpisodeCard
import art.anjing.tigertv.ui.components.SectionHeading
import art.anjing.tigertv.ui.components.UiMetrics
import art.anjing.tigertv.ui.components.UiSpacing
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import androidx.tv.material3.Text
import art.anjing.tigertv.domain.displaySourceName
import art.anjing.tigertv.ui.components.ActionButton
import art.anjing.tigertv.ui.components.ErrorMessage
import art.anjing.tigertv.ui.components.LoadingOverlay
import art.anjing.tigertv.ui.requestFocusSafely
import art.anjing.tigertv.ui.viewmodel.TigerTVViewModel
import art.anjing.tigertv.ui.viewmodel.PlaybackTarget
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private data class DanmakuPreheat(val from: PlaybackTarget, val server: String, val job: Job)

@OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(
    viewModel: TigerTVViewModel,
    onSettings: () -> Unit = {},
    onExitCleanup: () -> Unit = viewModel.detail.playback::close,
    onChooseSource: (() -> Unit)? = null,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val lifecycleState by lifecycleOwner.lifecycle.currentStateFlow.collectAsState()
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    val activity = context as? Activity
    val controller = remember { Media3Controller(context) }
    val playerScope = rememberCoroutineScope()
    var danmakuPreheat by remember { mutableStateOf<DanmakuPreheat?>(null) }
    val snapshot = controller.snapshot
    val playback = viewModel.detail.playback
    val session = playback.current
    val url = session?.url
    val playbackError = playback.errorMessage
    val blocked = playbackError != null || url == null || playback.isResolving
    var controls by remember { mutableStateOf(PlaybackControlsState()) }
    var focusArea by remember { mutableStateOf(PlayerFocusArea.Surface) }
    var focusRequest by remember { mutableStateOf(PlayerFocusArea.Surface to 0) }
    var consumedCenter by remember { mutableStateOf(false) }
    var showBuffering by remember { mutableStateOf(false) }
    var exiting by remember { mutableStateOf(false) }
    val preferences = remember(context) { DanmakuPreferences.of(context) }
    val playbackPreferences = remember(context) { PlaybackPreferences.of(context) }
    val playbackSettings by playbackPreferences.settings.collectAsState()
    var configuredServer by remember(preferences) { mutableStateOf(preferences.server) }
    DisposableEffect(preferences) {
        val unsubscribe = preferences.observeServer { configuredServer = it }
        onDispose { unsubscribe() }
    }
    val workTitle = session?.title.orEmpty()
    val workYear = session?.year.orEmpty()
    val nextEpisode = (session?.next as? NextEpisode.Direct)?.episode
    val episodePreferences = remember(preferences, session?.workId, session?.sourceKey, session?.line, session?.episode, session?.index, session?.uniqueEpisode) {
        preferences.forEpisode(session)
    }
    val initialDanmakuEnabled = if (episodePreferences.hasSavedEnabled()) {
        episodePreferences.enabled
    } else {
        session?.inheritedDanmaku ?: episodePreferences.enabled
    }
    val danmakuState = remember(episodePreferences) {
        DanmakuState(
            playerScope,
            viewModel::danmakuClient,
            initialDanmakuEnabled,
            rememberTitle = episodePreferences::rememberTitle,
            preferredTitle = episodePreferences::preferredTitle,
            workYear = workYear,
            playbackDurationMs = { controller.snapshot.durationMillis },
            episodeLabel = session?.episode.orEmpty(),
            rememberEpisode = episodePreferences::rememberEpisode,
            preferredEpisode = episodePreferences::preferredEpisode,
            rememberAutoEpisode = episodePreferences::rememberAutoEpisode,
            preferredAutoEpisode = episodePreferences::preferredAutoEpisode,
        )
    }
    DisposableEffect(danmakuState) { onDispose { danmakuState.close() } }
    LaunchedEffect(danmakuState, danmakuState.enabled, configuredServer) {
        danmakuState.configure(configuredServer)
        if (danmakuState.enabled && !danmakuState.hasComments && !danmakuState.busy &&
            configuredServer.isNotBlank()) {
            danmakuState.search(workTitle)
        }
    }
    val surfaceFocus = remember { FocusRequester() }
    val timelineFocus = remember { FocusRequester() }
    val playFocus = remember { FocusRequester() }
    val episodeFocus = remember { FocusRequester() }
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
    fun exitPlayer(chooseSource: Boolean = false) {
        if (exiting) return
        exiting = true
        finishSeek(false)
        controller.unload()
        if (chooseSource && onChooseSource != null) onChooseSource()
        else {
            onExitCleanup()
            onBack()
        }
    }
    fun switchEpisode(index: Int) {
        val active = session ?: return
        if (index !in active.episodes.indices) return
        finishSeek(false)
        controller.unload()
        playback.switchEpisode(active, index, danmakuState.enabled)
    }
    fun advance() {
        val active = session ?: return
        if (active.next == null || playback.findingNext) return
        finishSeek(false)
        controller.savePosition(force = true)
        playback.advance(active, danmakuState.enabled)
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
    LaunchedEffect(focusRequest, blocked, playbackError, windowFocused, lifecycleState) {
        if (!windowFocused || lifecycleState != Lifecycle.State.RESUMED) return@LaunchedEffect
        if (blocked) {
            if (playbackError == null) requestFocusSafely(surfaceFocus)
            return@LaunchedEffect
        }
        when (controls.overlay) {
            PlayerOverlay.Hidden -> requestFocusSafely(surfaceFocus)
            PlayerOverlay.SpeedMenu -> requestFocusSafely(speedOptionFocus)
            PlayerOverlay.DanmakuQuickMenu -> requestFocusSafely(danmakuOptionFocus)
            PlayerOverlay.DanmakuPicker, PlayerOverlay.EpisodePicker -> Unit
            PlayerOverlay.Controls, is PlayerOverlay.Seeking -> when (focusRequest.first) {
                PlayerFocusArea.Episodes -> requestFocusSafely(episodeFocus)
                PlayerFocusArea.Timeline -> requestFocusSafely(timelineFocus)
                PlayerFocusArea.SpeedButton -> requestFocusSafely(speedFocus)
                PlayerFocusArea.Danmaku -> requestFocusSafely(danmakuFocus)
                PlayerFocusArea.Actions, PlayerFocusArea.Surface, PlayerFocusArea.Speed, PlayerFocusArea.DanmakuOption -> requestFocusSafely(playFocus)
            }
        }
    }
    LaunchedEffect(snapshot.buffering, blocked) {
        showBuffering = false
        if (snapshot.buffering && !blocked) { delay(500); showBuffering = true }
    }
    LaunchedEffect(url, session?.attempt) {
        controls = PlaybackControlsState()
        consumedCenter = false
        requestFocus(PlayerFocusArea.Surface)
    }
    // A seek can change readiness while paused; it must not restore focus over navigation.
    LaunchedEffect(snapshot.playWhenReady, blocked) {
        if (lifecycleState == Lifecycle.State.RESUMED && windowFocused &&
            !snapshot.playWhenReady && snapshot.ready && !blocked &&
            controls.seek == null && !controls.danmakuPickerOpen) {
            showControls(PlayerFocusArea.Actions)
        }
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
        }
    }
    val endAction by rememberUpdatedState({
        if (session != null && controls.seek == null) {
            val advance = playbackSettings.autoNext && !exiting
            playback.ended(session, advance, danmakuState.enabled)
            if (!exiting && playback.current === session) showControls(PlayerFocusArea.Actions)
        }
    })
    DisposableEffect(url, session?.attempt) {
        val position = session?.let(playback::position)
        if (session != null && position != null) {
            val title = listOf(session.title, session.episode).filter { it.isNotBlank() }.joinToString(" · ")
            controller.load(session.url, position, title,
                onStarted = { playback.started(session) },
                onPosition = { pos, force -> playback.savePosition(session, pos, controller.playbackProgressPercent(pos), force = force) },
                onError = { playback.failed(session) },
                speed = playbackPreferences.speed(session.workId),
                onEnded = { if (playback.current === session) endAction() },
                onResumed = { playback.resumed(session) },
                onReplay = { playback.replay(session) })
            controller.play()
        }
        onDispose { controller.unload() }
    }
    LaunchedEffect(controller, controls.visible, blocked, lifecycleState) {
        if (!controls.visible || blocked || !lifecycleState.isAtLeast(Lifecycle.State.RESUMED)) return@LaunchedEffect
        controller.refresh()
        while (true) {
            delay(250)
            controller.refreshProgress()
        }
    }
    LaunchedEffect(session?.attempt, lifecycleState, blocked, playbackSettings.autoNext) {
        if (!playbackSettings.autoNext) controller.cancelNextPreheat()
        if (blocked || !lifecycleState.isAtLeast(Lifecycle.State.RESUMED)) return@LaunchedEffect
        while (true) {
            delay(5_000)
            controller.savePosition()
            if (playbackSettings.autoNext && nextEpisode != null) {
                controller.preheatNext(playerScope, nextEpisode.url)
            }
        }
    }
    LaunchedEffect(session, danmakuState.track, danmakuState.enabled, configuredServer, playbackSettings.autoNext) {
        val preheat = danmakuPreheat
        if (preheat != null && (session == null || preheat.server != configuredServer ||
                !danmakuState.enabled || !playbackSettings.autoNext ||
                preheat.from.workId != session.workId || preheat.from.source.resourceId != session.source.resourceId ||
                preheat.from.line != session.line || session.index !in preheat.from.index..preheat.from.index + 1)) {
            preheat.job.cancel()
            danmakuPreheat = null
        }
        if (session == null || !danmakuState.hasComments || !danmakuState.enabled ||
            !playbackSettings.autoNext || nextEpisode == null) return@LaunchedEffect
        delay(5_000)
        danmakuPreheat?.job?.cancel()
        val nextPreferences = preferences.forEpisode(session.copy(index = session.index + 1))
        val job = playerScope.launch { danmakuState.prefetchNext(nextEpisode.name, nextPreferences) }
        danmakuPreheat = DanmakuPreheat(session, configuredServer, job)
    }
    val cancelSeekOnBackground by rememberUpdatedState({ finishSeek(false) })
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> { cancelSeekOnBackground(); controller.onBackground() }
                Lifecycle.Event.ON_RESUME -> {
                    controller.onForeground()
                    if (controls.visible) controls = controls.show(SystemClock.elapsedRealtime())
                }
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
                    controls = controls.adjustSeek(seekDirection, controller.livePositionMillis, current.durationMillis,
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
                        KeyEvent.KEYCODE_MEDIA_PLAY -> controller.play()
                        KeyEvent.KEYCODE_MEDIA_PAUSE -> controller.pause()
                        else -> togglePlayback()
                    }
                    showControls(PlayerFocusArea.Actions)
                }
                true
            }
            KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                if (down && key.repeatCount == 0) {
                    if (code == KeyEvent.KEYCODE_MEDIA_NEXT) advance() else switchEpisode(session.index - 1)
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (down && controls.seek != null) finishSeek(false)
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

        key(danmakuState) {
            if (!blocked) DanmakuPlayback(controller, danmakuState, workTitle, controls.danmakuPickerOpen,
                onClose = {
                    if (controls.danmakuPickerOpen) {
                        controls = controls.closeDanmakuPicker(SystemClock.elapsedRealtime())
                        showControls(PlayerFocusArea.Danmaku)
                    }
                },
                onSettings = {
                    controls = controls.closeDanmakuPicker(SystemClock.elapsedRealtime())
                    showControls(PlayerFocusArea.Danmaku)
                    onSettings()
                })
        }
        if (!blocked && controls.visible) {
            val episode = session.episodes.getOrNull(session.index)
            if (controls.overlay == PlayerOverlay.EpisodePicker) {
                EpisodePicker(session, onClose = ::handleBack) { index ->
                    if (index == session.index) handleBack() else switchEpisode(index)
                }
            }
            PlaybackControls(
                title = listOfNotNull(session.title, episode?.name).filter { it.isNotBlank() }.joinToString(" · "),
                resource = displaySourceName(session.site),
                snapshot = snapshot, controls = controls,
                positionProvider = { controller.livePositionMillis },
                bufferedProvider = { controller.liveBufferedMillis },
                timelineFocus = timelineFocus, playFocus = playFocus,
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
                episodeFocus = episodeFocus,
                onEpisodes = if (session.episodes.size > 1) ({
                    finishSeek(false)
                    controls = controls.copy(overlay = PlayerOverlay.EpisodePicker)
                }) else null,
                canPrevious = session.index > 0,
                canNext = session.next != null && !playback.findingNext,
                onFocus = { area ->
                    focusArea = area
                    if (controls.seek != null && area != PlayerFocusArea.Timeline) finishSeek(false)
                    if ((controls.speedMenuOpen && area != PlayerFocusArea.Speed && area != PlayerFocusArea.SpeedButton) ||
                        (controls.danmakuQuickOpen && area != PlayerFocusArea.DanmakuOption && area != PlayerFocusArea.Danmaku)) {
                        controls = controls.returnToControls(SystemClock.elapsedRealtime())
                    }
                }, onPrevious = { switchEpisode(session.index - 1) }, onNext = ::advance,
                onTogglePlayback = ::togglePlayback,
                onSpeedMenu = {
                    finishSeek(false)
                    controls = controls.toggleSpeedMenu(SystemClock.elapsedRealtime())
                    requestFocus(if (controls.speedMenuOpen) PlayerFocusArea.Speed else PlayerFocusArea.SpeedButton)
                },
                onSpeed = {
                    controller.setSpeed(it)
                    playbackPreferences.saveSpeed(session.workId, it)
                    controls = controls.returnToControls(SystemClock.elapsedRealtime())
                    requestFocus(PlayerFocusArea.SpeedButton)
                }, onSeekTo = { controller.seekTo(it); interact() }
            )
        }
        if (playback.isResolving) {
            LoadingOverlay("正在加载播放资源…")
        } else if (playback.findingNext) {
            LoadingOverlay("正在查找下一集…")
        } else if (playback.nextLookup == NextLookup.Unavailable && controls.visible) {
            androidx.tv.material3.Text("未找到下一集", Modifier.align(Alignment.Center))
        } else if (showBuffering) {
            LoadingOverlay("缓冲中…")
        }
        playbackError?.let { error ->
            ErrorMessage(error, Modifier.background(Color.Black.copy(alpha = 0.9f)),
                onRetry = session?.let { active -> { playback.retry(active) } },
                extraAction = {
                    ActionButton(onClick = { exitPlayer(chooseSource = true) }) { Text("返回选源") }
                })
        }
    }
}

@Composable
private fun EpisodePicker(session: PlaybackTarget, onClose: () -> Unit, onSelect: (Int) -> Unit) {
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val current = remember { FocusRequester() }
        val grid = rememberLazyGridState(initialFirstVisibleItemIndex = session.index)
        LaunchedEffect(Unit) { requestFocusSafely(current) }
        Box(
            Modifier.fillMaxSize().padding(horizontal = UiMetrics.pageHorizontalPadding, vertical = UiMetrics.pageVerticalPadding),
            contentAlignment = Alignment.Center,
        ) {
            FloatingPanel(Modifier.widthIn(max = UiMetrics.dialogMaxWidth).fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().padding(horizontal = UiMetrics.dialogPadding, vertical = UiSpacing.lg)) {
                    SectionHeading("选集")
                    LazyVerticalGrid(columns = GridCells.Fixed(4), state = grid,
                        contentPadding = PaddingValues(vertical = UiSpacing.compact, horizontal = UiSpacing.xs),
                        verticalArrangement = Arrangement.spacedBy(UiSpacing.xs),
                        horizontalArrangement = Arrangement.spacedBy(UiSpacing.xs)) {
                        itemsIndexed(session.episodes) { index, episode ->
                            val selected = index == session.index
                            EpisodeCard(episode.name.ifBlank { "第 ${index + 1} 集" }, selected,
                                if (selected) Modifier.focusRequester(current) else Modifier) { onSelect(index) }
                        }
                    }
                }
            }
        }
    }
}
