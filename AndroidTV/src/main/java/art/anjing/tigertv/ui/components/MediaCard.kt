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
fun MediaCard(onClick: () -> Unit, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Card(
        onClick = onClick,
        scale = CardDefaults.scale(focusedScale = UiMetrics.subtleFocusScale),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(UiSpacing.compact),
            verticalArrangement = Arrangement.spacedBy(UiSpacing.sm)
        ) {
            content()
        }
    }
}

@Composable
fun MediaCardDetails(title: String, footer: String = "", information: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(UiSpacing.sm)) {
        Text(title, style = MaterialTheme.typography.titleMedium,
            minLines = 2, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Column(verticalArrangement = Arrangement.spacedBy(UiSpacing.xs)) {
            information()
            if (footer.isNotBlank()) {
                Text(footer, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
