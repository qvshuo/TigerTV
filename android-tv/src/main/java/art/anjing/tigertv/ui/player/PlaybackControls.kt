package art.anjing.tigertv.ui.player

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.focusable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material.icons.rounded.SubtitlesOff
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Border
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import androidx.tv.material3.Icon
import androidx.tv.material3.IconButton
import androidx.tv.material3.IconButtonDefaults
import androidx.tv.material3.ListItem
import androidx.tv.material3.ListItemDefaults
import androidx.tv.material3.Surface
import androidx.compose.ui.semantics.*
import androidx.compose.ui.platform.testTag
import art.anjing.tigertv.core.productDefaults
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import art.anjing.tigertv.ui.components.ActionButton
import art.anjing.tigertv.ui.components.UiMetrics
import art.anjing.tigertv.ui.components.UiSpacing
import kotlin.math.abs

enum class DanmakuAction { Toggle, Choose }

private val ControlsScrim = Brush.verticalGradient(
    0f to Color.Black.copy(alpha = 0.72f),
    0.17f to Color.Black.copy(alpha = 0.55f),
    0.32f to Color.Transparent,
    0.52f to Color.Transparent,
    1f to Color.Black.copy(alpha = 0.8f),
)

@Composable
fun PlaybackControls(
    title: String, resource: String, snapshot: PlayerSnapshot, controls: PlaybackControlsState,
    timelineFocus: FocusRequester, playFocus: FocusRequester, speedFocus: FocusRequester,
    speedOptionFocus: FocusRequester, danmakuFocus: FocusRequester, danmakuOptionFocus: FocusRequester,
    canPrevious: Boolean, canNext: Boolean, episodeFocus: FocusRequester, onEpisodes: (() -> Unit)?,
    onFocus: (PlayerFocusArea) -> Unit, onPrevious: () -> Unit, onNext: () -> Unit,
    onTogglePlayback: () -> Unit, onSpeedMenu: () -> Unit, onSpeed: (Float) -> Unit,
    onSeekTo: (Long) -> Unit, danmakuEnabled: Boolean,
    onDanmakuMenu: () -> Unit, onDanmakuAction: (DanmakuAction) -> Unit,
    positionProvider: () -> Long = { snapshot.positionMillis },
    bufferedProvider: () -> Long = { snapshot.bufferedMillis },
) {
    BoxWithConstraints(Modifier.fillMaxSize().background(ControlsScrim)) {
        val density = LocalDensity.current
        var danmakuWidth by remember { mutableStateOf(0.dp) }
        val stacked = maxWidth < 900.dp
        val actionsHeight = if (stacked) 132.dp else 64.dp
        val speedMenuHeight = (maxHeight - actionsHeight - 112.dp).coerceAtLeast(132.dp)
        Column(Modifier.align(Alignment.TopStart).padding(horizontal = UiMetrics.pageHorizontalPadding, vertical = UiMetrics.pageVerticalPadding)) {
            Text(title, color = Color.White, style = MaterialTheme.typography.headlineSmall,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(UiSpacing.sm))
            Text(resource, color = Color.White.copy(alpha = 0.85f), style = MaterialTheme.typography.bodyMedium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal = UiMetrics.pageHorizontalPadding, vertical = UiMetrics.pageVerticalPadding),
            verticalArrangement = Arrangement.spacedBy(UiSpacing.sm)) {
            if (controls.danmakuQuickOpen) {
                Surface(modifier = Modifier.align(Alignment.End).padding(end = UiSpacing.md).width(152.dp).heightIn(max = speedMenuHeight),
                    shape = MaterialTheme.shapes.extraLarge, tonalElevation = 3.dp) {
                    Column(Modifier.verticalScroll(rememberScrollState()).padding(UiSpacing.compact).focusGroup(), verticalArrangement = Arrangement.spacedBy(UiSpacing.xs)) {
                        ListItem(selected = false, onClick = { onDanmakuAction(DanmakuAction.Toggle) },
                            scale = ListItemDefaults.scale(focusedScale = UiMetrics.focusedScale),
                            shape = ListItemDefaults.shape(shape = MaterialTheme.shapes.large),
                            headlineContent = { Text(if (danmakuEnabled) "关闭弹幕" else "开启弹幕", style = MaterialTheme.typography.labelLarge) },
                            modifier = Modifier.fillMaxWidth().heightIn(min = UiMetrics.compactControlHeight).testTag("danmaku-action-0")
                                .focusProperties { left = FocusRequester.Cancel; right = FocusRequester.Cancel; up = FocusRequester.Cancel }
                                .onFocusChanged { if (it.isFocused) onFocus(PlayerFocusArea.DanmakuOption) })
                        ListItem(selected = false, onClick = { onDanmakuAction(DanmakuAction.Choose) },
                            scale = ListItemDefaults.scale(focusedScale = UiMetrics.focusedScale),
                            shape = ListItemDefaults.shape(shape = MaterialTheme.shapes.large),
                            headlineContent = { Text("选择弹幕", style = MaterialTheme.typography.labelLarge) },
                            modifier = Modifier.fillMaxWidth().heightIn(min = UiMetrics.compactControlHeight).testTag("danmaku-action-1").focusRequester(danmakuOptionFocus)
                                .focusProperties { left = FocusRequester.Cancel; right = FocusRequester.Cancel; down = danmakuFocus }
                                .onFocusChanged { if (it.isFocused) onFocus(PlayerFocusArea.DanmakuOption) })

                    }
                }
            }
            if (controls.speedMenuOpen) {
                Surface(modifier = Modifier.align(Alignment.End).padding(end = UiSpacing.md + danmakuWidth + UiSpacing.compact).width(152.dp).heightIn(max = speedMenuHeight),
                    shape = MaterialTheme.shapes.extraLarge, tonalElevation = 3.dp) {
                    val speeds = productDefaults.playbackSpeeds
                    val focusedSpeed = speeds.minBy { abs(it - snapshot.speed) }
                    Column(Modifier.verticalScroll(rememberScrollState()).padding(UiSpacing.compact).focusGroup(),
                        verticalArrangement = Arrangement.spacedBy(UiSpacing.xs)) {
                        speeds.forEachIndexed { index, speed ->
                            ListItem(selected = snapshot.speed == speed, onClick = { onSpeed(speed) },
                                scale = ListItemDefaults.scale(focusedScale = UiMetrics.focusedScale),
                                shape = ListItemDefaults.shape(shape = MaterialTheme.shapes.large),
                                headlineContent = { Text("${speed}×", style = MaterialTheme.typography.labelLarge) },
                                trailingContent = {
                                    Icon(Icons.Rounded.Check, contentDescription = null,
                                        modifier = Modifier.size(20.dp).alpha(if (snapshot.speed == speed) 1f else 0f))
                                },
                                modifier = Modifier.fillMaxWidth().heightIn(min = UiMetrics.compactControlHeight)
                                .then(if (focusedSpeed == speed) Modifier.focusRequester(speedOptionFocus) else Modifier)
                                .focusProperties {
                                    left = FocusRequester.Cancel
                                    right = FocusRequester.Cancel
                                    if (index == 0) up = FocusRequester.Cancel
                                    if (index == speeds.lastIndex) down = speedFocus
                                }
                                .onFocusChanged { if (it.isFocused) onFocus(PlayerFocusArea.Speed) })
                        }
                    }
                }
            }
            if (!controls.speedMenuOpen && !controls.danmakuQuickOpen) {
                PlaybackTimelineSection(
                    snapshot = snapshot,
                    seek = controls.seek,
                    positionProvider = positionProvider,
                    bufferedProvider = bufferedProvider,
                    timelineFocus = timelineFocus,
                    playFocus = playFocus,
                    onFocus = onFocus,
                    onSeekTo = onSeekTo,
                )
            }
            val previousFocus = remember { FocusRequester() }
            val nextFocus = remember { FocusRequester() }
            Box(Modifier.fillMaxWidth().padding(horizontal = UiSpacing.md).height(actionsHeight).focusGroup()) {
                val actionNavigation = Modifier.focusProperties {
                    up = when (controls.overlay) {
                        PlayerOverlay.SpeedMenu -> speedOptionFocus
                        PlayerOverlay.DanmakuQuickMenu -> danmakuOptionFocus
                        PlayerOverlay.Controls, is PlayerOverlay.Seeking, PlayerOverlay.DanmakuPicker, PlayerOverlay.EpisodePicker -> timelineFocus
                        PlayerOverlay.Hidden -> FocusRequester.Default
                    }
                    down = if (stacked) speedFocus else FocusRequester.Cancel
                }
                val actionModifier = actionNavigation.onFocusChanged { if (it.isFocused) onFocus(PlayerFocusArea.Actions) }
                val leftAction = if (onEpisodes != null) episodeFocus else FocusRequester.Cancel
                if (onEpisodes != null) {
                    ActionButton(onClick = onEpisodes,
                        modifier = Modifier.align(if (stacked) Alignment.BottomStart else Alignment.CenterStart)
                            .testTag("player-episodes").focusRequester(episodeFocus).then(actionNavigation)
                            .onFocusChanged { if (it.isFocused) onFocus(PlayerFocusArea.Episodes) }
                            .focusProperties {
                                left = FocusRequester.Cancel
                                right = if (canPrevious) previousFocus else playFocus
                            }) { Text("选集") }
                }
                val transportBorder = IconButtonDefaults.border(
                    focusedBorder = Border(BorderStroke(UiMetrics.focusBorderWidth, MaterialTheme.colorScheme.onSurface))
                )
                Row(Modifier.align(if (stacked) Alignment.TopCenter else Alignment.Center), horizontalArrangement = Arrangement.spacedBy(20.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    IconButton(scale = IconButtonDefaults.scale(focusedScale = UiMetrics.iconFocusScale), border = transportBorder, onClick = onPrevious, enabled = canPrevious,
                        modifier = Modifier.testTag("player-previous").focusRequester(previousFocus).size(UiMetrics.controlHeight).then(actionModifier).focusProperties {
                            canFocus = canPrevious; left = leftAction; right = playFocus
                        }) {
                        Icon(Icons.Rounded.SkipPrevious, contentDescription = "上一集", modifier = Modifier.size(UiMetrics.iconSize))
                    }
                    val playTag = if (snapshot.ended) "player-replay" else if (snapshot.playWhenReady) "player-pause" else "player-play"
                    IconButton(scale = IconButtonDefaults.scale(focusedScale = UiMetrics.iconFocusScale), border = transportBorder, onClick = onTogglePlayback,
                        modifier = Modifier.testTag(playTag).focusRequester(playFocus).size(UiMetrics.controlHeight).then(actionModifier).focusProperties {
                            left = if (canPrevious) previousFocus else leftAction
                            right = if (canNext) nextFocus else speedFocus
                        }) {
                        val icon = if (snapshot.ended) Icons.Rounded.Replay else if (snapshot.playWhenReady) Icons.Rounded.Pause else Icons.Rounded.PlayArrow
                        Icon(icon, contentDescription = if (snapshot.ended) "重播" else if (snapshot.playWhenReady) "暂停" else "播放",
                            modifier = Modifier.size(if (snapshot.ended) 32.dp else 40.dp))
                    }
                    IconButton(scale = IconButtonDefaults.scale(focusedScale = UiMetrics.iconFocusScale), border = transportBorder, onClick = onNext, enabled = canNext,
                        modifier = Modifier.testTag("player-next").focusRequester(nextFocus).size(UiMetrics.controlHeight).then(actionModifier).focusProperties {
                            canFocus = canNext; left = playFocus; right = speedFocus
                        }) {
                        Icon(Icons.Rounded.SkipNext, contentDescription = "下一集", modifier = Modifier.size(UiMetrics.iconSize))
                    }
                }
                Row(Modifier.align(if (stacked) Alignment.BottomEnd else Alignment.CenterEnd), horizontalArrangement = Arrangement.spacedBy(UiSpacing.compact), verticalAlignment = Alignment.CenterVertically) {
                ActionButton(onClick = onSpeedMenu,
                    modifier = Modifier.testTag("player-speed").focusRequester(speedFocus).onFocusChanged { if (it.isFocused) onFocus(PlayerFocusArea.SpeedButton) }.semantics { contentDescription = "倍速 ${snapshot.speed}×" }.focusProperties {
                        left = if (canNext) nextFocus else playFocus; right = danmakuFocus
                        up = when (controls.overlay) {
                            PlayerOverlay.DanmakuQuickMenu -> danmakuOptionFocus
                            PlayerOverlay.SpeedMenu -> speedOptionFocus
                            PlayerOverlay.Controls, is PlayerOverlay.Seeking, PlayerOverlay.DanmakuPicker, PlayerOverlay.EpisodePicker -> if (stacked) playFocus else timelineFocus
                            PlayerOverlay.Hidden -> FocusRequester.Default
                        }
                        down = FocusRequester.Cancel
                    }, contentPadding = PaddingValues(horizontal = 20.dp)) {
                    Icon(Icons.Rounded.Speed, contentDescription = null, modifier = Modifier.size(UiMetrics.iconSize))
                    Spacer(Modifier.width(UiSpacing.sm))
                    Text("倍速", style = MaterialTheme.typography.labelLarge, maxLines = 1)
                }
                ActionButton(onClick = onDanmakuMenu, modifier = Modifier.testTag("player-danmaku").semantics { contentDescription = if (danmakuEnabled) "弹幕已开启" else "弹幕已关闭" }.onSizeChanged { danmakuWidth = with(density) { it.width.toDp() } }.focusRequester(danmakuFocus)
                    .focusProperties { left = speedFocus; right = FocusRequester.Cancel; up = when (controls.overlay) {
                        PlayerOverlay.DanmakuQuickMenu -> danmakuOptionFocus
                        PlayerOverlay.SpeedMenu -> speedOptionFocus
                        PlayerOverlay.Controls, is PlayerOverlay.Seeking, PlayerOverlay.DanmakuPicker, PlayerOverlay.EpisodePicker -> if (stacked) playFocus else timelineFocus
                        PlayerOverlay.Hidden -> FocusRequester.Default
                    }; down = FocusRequester.Cancel }
                    .onFocusChanged { if (it.isFocused) onFocus(PlayerFocusArea.Danmaku) }, contentPadding = PaddingValues(horizontal = 20.dp)) {
                    Icon(if (danmakuEnabled) Icons.Rounded.Subtitles else Icons.Rounded.SubtitlesOff, contentDescription = null, modifier = Modifier.size(UiMetrics.iconSize))
                    Spacer(Modifier.width(UiSpacing.sm))
                    Text("弹幕", style = MaterialTheme.typography.labelLarge, maxLines = 1)
                }
                }
            }
        }
    }
}

@Composable
private fun PlaybackTimelineSection(
    snapshot: PlayerSnapshot,
    seek: SeekPreview?,
    positionProvider: () -> Long,
    bufferedProvider: () -> Long,
    timelineFocus: FocusRequester,
    playFocus: FocusRequester,
    onFocus: (PlayerFocusArea) -> Unit,
    onSeekTo: (Long) -> Unit,
) {
    val position = seek?.targetMillis ?: positionProvider()
    Box(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(start = UiSpacing.md, end = UiSpacing.md, bottom = 32.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            val timeStyle = MaterialTheme.typography.bodyLarge.copy(fontFeatureSettings = "tnum")
            Text(formatPlaybackTime(position), color = Color.White, style = timeStyle)
            seek?.let {
                val delta = it.targetMillis - it.originMillis
                val deltaText = (if (delta >= 0) "+" else "−") + formatPlaybackTime(abs(delta))
                val stepHint = if (it.stepMillis > 10_000L) " · ${it.stepMillis / 1_000}s/步" else ""
                Text(deltaText + stepHint, color = Color.White, style = timeStyle)
            }
            Text(if (snapshot.durationMillis > 0) formatPlaybackTime(snapshot.durationMillis) else "时长未知",
                color = Color.White.copy(alpha = 0.65f), style = timeStyle)
        }
        PlaybackTimeline(snapshot, positionProvider, bufferedProvider, seek?.targetMillis, timelineFocus, playFocus, onFocus, onSeekTo, Modifier.matchParentSize())
    }
    if (!snapshot.seekable) {
        Text(if (!snapshot.ready && snapshot.durationMillis == 0L) "正在获取时长…" else "当前视频不支持快进快退",
            color = Color.White.copy(alpha = 0.7f), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun PlaybackTimeline(
    snapshot: PlayerSnapshot,
    positionProvider: () -> Long,
    bufferedProvider: () -> Long,
    seekTargetMillis: Long?,
    timelineFocus: FocusRequester,
    playFocus: FocusRequester,
    onFocus: (PlayerFocusArea) -> Unit,
    onSeekTo: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    val seeking = seekTargetMillis != null
    val highlighted = focused || seeking
    val position = seekTargetMillis ?: positionProvider()
    val progress = if (snapshot.durationMillis > 0) (position.toFloat() / snapshot.durationMillis).coerceIn(0f, 1f) else 0f
    val colors = MaterialTheme.colorScheme
    val trackColor = colors.onSurface.copy(alpha = 0.16f)
    val bufferedColor = colors.onSurfaceVariant.copy(alpha = 0.5f)
    val activeColor = colors.primary.copy(alpha = if (highlighted) 1f else 0.72f)
    val thumbColor = colors.primary.copy(alpha = if (highlighted) 1f else 0.5f)
    Box(modifier.testTag("player-timeline").fillMaxWidth().heightIn(min = 56.dp).focusRequester(timelineFocus).focusProperties {
        up = FocusRequester.Cancel
        down = playFocus
        left = FocusRequester.Cancel
        right = FocusRequester.Cancel
    }.onFocusChanged {
        focused = it.isFocused
        if (it.isFocused) onFocus(PlayerFocusArea.Timeline)
    }.semantics {
        contentDescription = "播放进度"
        progressBarRangeInfo = ProgressBarRangeInfo(progress, 0f..1f)
        if (snapshot.seekable) setProgress { fraction ->
            onSeekTo((fraction.coerceIn(0f, 1f) * snapshot.durationMillis).toLong())
            true
        }
    }.focusable()) {
        Canvas(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .padding(start = UiSpacing.md, end = UiSpacing.md, bottom = UiSpacing.xs).height(24.dp).clearAndSetSemantics {},
        ) {
            val bufferedRatio = if (snapshot.durationMillis > 0) (bufferedProvider().toFloat() / snapshot.durationMillis).coerceIn(0f, 1f) else 0f
            val trackHeight = (if (highlighted) 6.dp else 4.dp).toPx()
            val trackTop = (size.height - trackHeight) / 2f
            val radius = CornerRadius(trackHeight / 2f, trackHeight / 2f)
            drawRoundRect(trackColor, Offset(0f, trackTop), Size(size.width, trackHeight), radius)
            if (bufferedRatio > 0f) {
                drawRoundRect(bufferedColor, Offset(0f, trackTop), Size(size.width * bufferedRatio, trackHeight), radius)
            }
            if (progress > 0f) {
                drawRoundRect(activeColor, Offset(0f, trackTop), Size(size.width * progress, trackHeight), radius)
            }
            val thumbCenter = Offset(size.width * progress, size.height / 2f)
            if (highlighted) {
                drawCircle(colors.primary.copy(alpha = 0.28f), radius = 12.dp.toPx(), center = thumbCenter)
            }
            val thumbRadius = (if (highlighted) 8.dp else 6.dp).toPx()
            drawCircle(thumbColor, radius = thumbRadius, center = thumbCenter)
        }
    }
}
