package art.anjing.tigertv.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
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
    content: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Card(
        shape = CardDefaults.shape(MaterialTheme.shapes.large),
        onClick = onClick,
        onLongClick = onLongClick,
        scale = CardDefaults.scale(focusedScale = UiMetrics.cardFocusScale),
        colors = CardDefaults.colors(
            containerColor = colors.surface,
            contentColor = colors.onSurface,
            focusedContainerColor = colors.surfaceVariant, focusedContentColor = colors.onSurface,
        ),
        border = CardDefaults.border(focusedBorder = focusRing()),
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
