package art.anjing.tigertv.ui.components

import androidx.compose.ui.unit.dp

object UiSpacing {
    val xs = 4.dp
    val sm = 8.dp
    val compact = 12.dp
    val md = 16.dp
    val lg = 24.dp
    val xl = 32.dp
    val choiceRow = compact / 2
}

object UiMetrics {
    const val focusedScale = 1.1f
    const val subtleFocusScale = 1f + (focusedScale - 1f) / 2f
    const val quarterFocusScale = 1f + (focusedScale - 1f) / 4f
    val choiceHeight = 36.dp
    val pageHorizontalPadding = 48.dp
    val pageVerticalPadding = 20.dp
    val cardGridHorizontalPadding = UiSpacing.compact
    val cardGridVerticalPadding = UiSpacing.md
    val cardGap = UiSpacing.md
    val iconSize = 24.dp
    val compactLoadingIndicator = 20.dp
    val loadingIndicator = 32.dp
    val controlHeight = 56.dp
    val compactControlHeight = 48.dp
    val posterWidth = 128.dp
    val posterHeight = 192.dp
}
