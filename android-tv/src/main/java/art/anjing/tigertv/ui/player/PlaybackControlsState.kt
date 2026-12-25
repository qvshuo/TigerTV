package art.anjing.tigertv.ui.player

data class SeekPreview(
    val originMillis: Long,
    val targetMillis: Long,
    val wasPlaying: Boolean,
    val keyCode: Int,
    val startedAtMillis: Long,
    val lastStepAtMillis: Long,
    val direction: Int = 1,
    val stepMillis: Long = 10_000L,
)

enum class PlayerFocusArea { Surface, Timeline, Actions, Episodes, Speed, SpeedButton, Danmaku, DanmakuOption }

sealed interface PlayerOverlay {
    data object Hidden : PlayerOverlay
    data object Controls : PlayerOverlay
    data class Seeking(val preview: SeekPreview) : PlayerOverlay
    data object SpeedMenu : PlayerOverlay
    data object DanmakuQuickMenu : PlayerOverlay
    data object EpisodePicker : PlayerOverlay
    data object DanmakuPicker : PlayerOverlay
}

data class PlayerBackTransition(
    val state: PlaybackControlsState,
    val focusArea: PlayerFocusArea? = null,
    val cancelledSeek: SeekPreview? = null,
    val exitPlayer: Boolean = false,
)

data class PlaybackControlsState(
    val overlay: PlayerOverlay = PlayerOverlay.Hidden,
    val lastInteractionMillis: Long = 0,
) {
    val visible: Boolean get() = overlay != PlayerOverlay.Hidden
    val speedMenuOpen: Boolean get() = overlay == PlayerOverlay.SpeedMenu
    val danmakuQuickOpen: Boolean get() = overlay == PlayerOverlay.DanmakuQuickMenu
    val danmakuPickerOpen: Boolean get() = overlay == PlayerOverlay.DanmakuPicker
    val seek: SeekPreview? get() = (overlay as? PlayerOverlay.Seeking)?.preview

    fun show(nowMillis: Long) = if (overlay == PlayerOverlay.Hidden) {
        copy(overlay = PlayerOverlay.Controls, lastInteractionMillis = nowMillis)
    } else {
        copy(lastInteractionMillis = nowMillis)
    }

    fun returnToControls(nowMillis: Long) =
        copy(overlay = PlayerOverlay.Controls, lastInteractionMillis = nowMillis)

    fun hide() = copy(overlay = PlayerOverlay.Hidden)

    fun toggleSpeedMenu(nowMillis: Long) = copy(
        overlay = if (overlay == PlayerOverlay.SpeedMenu) PlayerOverlay.Controls else PlayerOverlay.SpeedMenu,
        lastInteractionMillis = nowMillis,
    )

    fun toggleDanmakuQuick(nowMillis: Long) = copy(
        overlay = if (overlay == PlayerOverlay.DanmakuQuickMenu) PlayerOverlay.Controls else PlayerOverlay.DanmakuQuickMenu,
        lastInteractionMillis = nowMillis,
    )

    fun openDanmakuPicker(nowMillis: Long) =
        copy(overlay = PlayerOverlay.DanmakuPicker, lastInteractionMillis = nowMillis)

    fun closeDanmakuPicker(nowMillis: Long) =
        if (overlay == PlayerOverlay.DanmakuPicker) returnToControls(nowMillis) else this

    fun finishSeek(nowMillis: Long) =
        if (overlay is PlayerOverlay.Seeking) returnToControls(nowMillis) else this

    fun adjustSeek(
        direction: Int, positionMillis: Long, durationMillis: Long, playing: Boolean,
        keyCode: Int, nowMillis: Long, repeated: Boolean
    ): PlaybackControlsState {
        if (durationMillis <= 0) return returnToControls(nowMillis)
        val preview = seek ?: SeekPreview(positionMillis, positionMillis, playing, keyCode, nowMillis, nowMillis, direction)
        if (repeated && direction == preview.direction && nowMillis - preview.lastStepAtMillis < 120) return this
        val resetPace = !repeated || direction != preview.direction
        val startedAt = if (resetPace) nowMillis else preview.startedAtMillis
        val heldMillis = if (resetPace) 0L else nowMillis - startedAt
        val step = when {
            heldMillis >= 4_000 -> 60_000L
            heldMillis >= 1_500 -> 30_000L
            else -> 10_000L
        }
        // Leave room before the end so seeking cannot accidentally complete the episode.
        val maximum = (durationMillis - 1_000).coerceAtLeast(0)
        val target = (preview.targetMillis + direction * step).coerceIn(0, maximum)
        return copy(
            overlay = PlayerOverlay.Seeking(
                preview.copy(
                    targetMillis = target,
                    keyCode = keyCode,
                    startedAtMillis = startedAt,
                    lastStepAtMillis = nowMillis,
                    direction = direction,
                    stepMillis = step,
                )
            ),
            lastInteractionMillis = nowMillis,
        )
    }

    fun allowsDirectSeek(focusArea: PlayerFocusArea, dedicatedSeek: Boolean): Boolean = when (overlay) {
        PlayerOverlay.Hidden -> true
        PlayerOverlay.Controls -> dedicatedSeek || focusArea == PlayerFocusArea.Timeline
        is PlayerOverlay.Seeking -> true
        PlayerOverlay.SpeedMenu, PlayerOverlay.DanmakuQuickMenu -> dedicatedSeek
        PlayerOverlay.DanmakuPicker, PlayerOverlay.EpisodePicker -> false
    }

    fun back(nowMillis: Long, blocked: Boolean): PlayerBackTransition {
        if (blocked) return PlayerBackTransition(this, exitPlayer = true)
        return when (val current = overlay) {
            PlayerOverlay.EpisodePicker -> PlayerBackTransition(returnToControls(nowMillis), focusArea = PlayerFocusArea.Episodes)
            PlayerOverlay.DanmakuPicker, PlayerOverlay.DanmakuQuickMenu ->
                PlayerBackTransition(returnToControls(nowMillis), focusArea = PlayerFocusArea.Danmaku)
            is PlayerOverlay.Seeking ->
                PlayerBackTransition(returnToControls(nowMillis), cancelledSeek = current.preview)
            PlayerOverlay.SpeedMenu ->
                PlayerBackTransition(returnToControls(nowMillis), focusArea = PlayerFocusArea.SpeedButton)
            PlayerOverlay.Controls ->
                PlayerBackTransition(hide(), focusArea = PlayerFocusArea.Surface)
            PlayerOverlay.Hidden ->
                PlayerBackTransition(this, exitPlayer = true)
        }
    }

    fun shouldAutoHide(nowMillis: Long, playing: Boolean): Boolean =
        overlay == PlayerOverlay.Controls && playing && nowMillis - lastInteractionMillis >= 5_000
}

fun formatPlaybackTime(millis: Long): String {
    val seconds = millis.coerceAtLeast(0) / 1_000
    val hours = seconds / 3_600
    val minutes = seconds / 60 % 60
    val remainder = seconds % 60
    val clock = "${minutes.toString().padStart(2, '0')}:${remainder.toString().padStart(2, '0')}"
    return if (hours > 0) "$hours:$clock" else clock
}
