package art.anjing.tigertv.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.tv.material3.Border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text
import androidx.compose.ui.text.style.TextOverflow
import androidx.tv.material3.Card
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun MediaCard(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onLongClick: (() -> Unit)? = null,
    outlined: Boolean = false,
    content: @Composable () -> Unit,
) {
    Card(
        onClick = onClick,
        onLongClick = onLongClick,
        scale = CardDefaults.scale(focusedScale = UiMetrics.cardFocusScale),
        colors = CardDefaults.colors(containerColor = MaterialTheme.colorScheme.surface,
            focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant),
        border = CardDefaults.border(
            border = if (outlined) Border(BorderStroke(1.dp, MaterialTheme.colorScheme.borderVariant)) else Border.None,
            focusedBorder = Border(BorderStroke(UiMetrics.focusBorderWidth, MaterialTheme.colorScheme.onSurface))
        ),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(UiSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(UiSpacing.sm)
        ) {
            content()
        }
    }
}

@Composable
fun MediaCardDetails(title: String, year: String, info: String, status: String) {
    Column(verticalArrangement = Arrangement.spacedBy(UiSpacing.xs)) {
        Text(title, style = MaterialTheme.typography.titleMedium,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        val metadata = listOf(year.takeUnless { it == "0" }.orEmpty(), info)
            .filter { it.isNotBlank() }.joinToString(" · ")
        for (line in listOf(metadata, status).filter { it.isNotBlank() }) {
            Text(line, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
