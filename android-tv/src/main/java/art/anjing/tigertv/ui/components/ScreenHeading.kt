package art.anjing.tigertv.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.tv.material3.Border
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.IconButton
import androidx.tv.material3.IconButtonDefaults
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text

@Composable
internal fun ScreenTitle(title: String, modifier: Modifier = Modifier) {
    Box(modifier.heightIn(min = UiMetrics.controlHeight), contentAlignment = Alignment.CenterStart) {
        Text(title, modifier = Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineMedium,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun SectionHeading(title: String, modifier: Modifier = Modifier) {
    Text(title, modifier = modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge,
        fontWeight = FontWeight.SemiBold)
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun ToolbarAction(icon: ImageVector, label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    IconButton(onClick = onClick, modifier = modifier.size(UiMetrics.controlHeight),
        colors = IconButtonDefaults.colors(focusedContainerColor = colors.surfaceVariant, focusedContentColor = colors.onSurface),
        border = IconButtonDefaults.border(focusedBorder = Border(BorderStroke(UiMetrics.focusBorderWidth, colors.onSurface))),
        scale = IconButtonDefaults.scale(focusedScale = UiMetrics.iconFocusScale)) {
        Icon(icon, contentDescription = label, modifier = Modifier.size(UiMetrics.iconSize))
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun ToolbarTextAction(label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    ActionButton(
        onClick = onClick,
        modifier = modifier,
        colors = ButtonDefaults.colors(
            containerColor = Color.Transparent,
            contentColor = colors.onSurface,
            focusedContainerColor = colors.surfaceVariant,
            focusedContentColor = colors.onSurface,
        ),
        contentPadding = PaddingValues(horizontal = UiSpacing.md),
    ) {
        Text(label, style = MaterialTheme.typography.titleMedium, maxLines = 1)
    }
}
