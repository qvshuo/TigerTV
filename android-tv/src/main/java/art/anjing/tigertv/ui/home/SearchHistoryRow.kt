package art.anjing.tigertv.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.focus.onFocusChanged
import androidx.tv.material3.MaterialTheme
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import art.anjing.tigertv.ui.components.ActionButton
import art.anjing.tigertv.ui.components.SectionHeading
import art.anjing.tigertv.ui.components.UiMetrics
import art.anjing.tigertv.ui.components.UiSpacing
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import art.anjing.tigertv.ui.components.SelectionChip
import androidx.tv.material3.Text
import art.anjing.tigertv.R

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun SearchHistoryRow(
    history: List<String>,
    onSelect: (String) -> Unit,
    onRemove: (String) -> Unit,
    onClear: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(UiSpacing.md)) {
                SectionHeading(stringResource(R.string.history_title))
                if (focused) Text("长按删除", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            ActionButton(onClick = onClear, height = UiMetrics.compactControlHeight, colors = ButtonDefaults.colors(containerColor = Color.Transparent),
                contentPadding = PaddingValues(horizontal = UiSpacing.md)) {
                Text(stringResource(R.string.clear_history))
            }
        }
        Spacer(modifier = Modifier.height(UiSpacing.compact))
        LazyRow(
            modifier = Modifier.onFocusChanged { focused = it.hasFocus },
            horizontalArrangement = Arrangement.spacedBy(UiSpacing.compact),
            contentPadding = PaddingValues(horizontal = UiSpacing.md, vertical = UiSpacing.sm)
        ) {
            items(history, key = { it }) { item ->
                SelectionChip(
                    selected = false,
                    verticalPadding = UiSpacing.xs,
                    onClick = { onSelect(item) },
                    onLongClick = { onRemove(item) },
                    modifier = Modifier.semantics { onLongClick(label = "删除记录", action = null) },
                ) {
                    Text(item, maxLines = 1)
                }
            }
        }
    }
}
