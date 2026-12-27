package art.anjing.tigertv.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.IconButton
import androidx.tv.material3.IconButtonDefaults
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text

@Composable
internal fun ScreenTitle(title: String, modifier: Modifier = Modifier, maxLines: Int = 1) {
    Box(modifier.heightIn(min = UiMetrics.controlHeight), contentAlignment = Alignment.CenterStart) {
        Text(title, modifier = Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineMedium,
            maxLines = maxLines, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun SectionHeading(title: String, modifier: Modifier = Modifier) {
    Text(title, modifier = modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun ToolbarAction(icon: ImageVector, label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    IconButton(onClick = onClick, modifier = modifier.size(UiMetrics.controlHeight),
        colors = IconButtonDefaults.colors(containerColor = Color.Transparent,
            focusedContainerColor = colors.secondaryContainer, focusedContentColor = colors.onSurface),
        border = IconButtonDefaults.border(focusedBorder = focusRing()),
        scale = IconButtonDefaults.scale(focusedScale = UiMetrics.iconFocusScale, pressedScale = UiMetrics.pressedScale)) {
        Icon(icon, contentDescription = label, modifier = Modifier.size(UiMetrics.iconSize))
    }
}
