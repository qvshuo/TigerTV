package art.anjing.tigertv.ui.components

import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.tv.material3.Text
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.ProvideTextStyle
import androidx.tv.material3.SelectableSurfaceDefaults
import androidx.tv.material3.Surface

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun SelectionChip(
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onLongClick: (() -> Unit)? = null,
    verticalPadding: Dp = UiSpacing.choiceRow,
    focusedScale: Float = UiMetrics.focusedScale,
    content: @Composable () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        selected = selected, onClick = onClick, onLongClick = onLongClick, modifier = modifier, enabled = enabled,
        shape = SelectableSurfaceDefaults.shape(CircleShape),
        colors = SelectableSurfaceDefaults.colors(
            containerColor = colors.surfaceVariant, contentColor = colors.onSurface,
            selectedContainerColor = colors.primary, selectedContentColor = colors.onPrimary,
            focusedContainerColor = colors.secondaryContainer, focusedContentColor = colors.onSurface,
            focusedSelectedContainerColor = colors.primary, focusedSelectedContentColor = colors.onPrimary,
        ),
        border = SelectableSurfaceDefaults.border(
            focusedBorder = focusRing(),
            focusedSelectedBorder = focusRing(),
        ),
        scale = SelectableSurfaceDefaults.scale(focusedScale = focusedScale, pressedScale = UiMetrics.pressedScale,
            pressedSelectedScale = UiMetrics.pressedScale),
    ) {
        Box(Modifier.heightIn(min = UiMetrics.choiceHeight).padding(horizontal = UiSpacing.compact, vertical = verticalPadding),
            contentAlignment = Alignment.Center) {
            ProvideTextStyle(MaterialTheme.typography.labelLarge, content)
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun EpisodeCard(label: String, isSelected: Boolean, modifier: Modifier, onPlay: () -> Unit) {
    SelectionChip(selected = isSelected, onClick = onPlay,
        focusedScale = UiMetrics.choiceFocusScale,
        modifier = modifier.fillMaxWidth().padding(horizontal = UiSpacing.xs, vertical = UiSpacing.xs)) {
        Text(label, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}
