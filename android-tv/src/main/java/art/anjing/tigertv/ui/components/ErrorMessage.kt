package art.anjing.tigertv.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import art.anjing.tigertv.ui.requestFocusSafely
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import art.anjing.tigertv.R

@Composable
fun ErrorMessage(
    message: String,
    modifier: Modifier = Modifier,
    onRetry: (() -> Unit)? = null,
    compact: Boolean = false,
    focusRetry: Boolean = true,
    extraAction: @Composable (() -> Unit)? = null
) {
    val announcement = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    val retryFocus = remember { FocusRequester() }
    LaunchedEffect(message) { if (focusRetry && onRetry != null) requestFocusSafely(retryFocus) }
    val retry: @Composable () -> Unit = {
        if (onRetry != null) {
            ActionButton(onClick = onRetry, modifier = Modifier.focusRequester(retryFocus)) {
                Text(stringResource(R.string.retry))
            }
        }
    }
    if (compact) {
        Row(modifier.fillMaxWidth().heightIn(min = UiMetrics.controlHeight + UiSpacing.sm * 2),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(UiSpacing.md)) {
            Text(message, modifier = announcement.weight(1f), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error)
            retry()
        }
    } else {
        Column(modifier = modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(UiSpacing.md, Alignment.CenterVertically)) {
            Text(message, modifier = announcement, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.error)
            Row(horizontalArrangement = Arrangement.spacedBy(UiSpacing.sm)) {
                retry()
                extraAction?.invoke()
            }
        }
    }
}

@Composable
fun EmptyState(message: String, modifier: Modifier = Modifier, centered: Boolean = true) {
    val content: @Composable () -> Unit = {
        Text(
            message,
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
    if (centered) {
        Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) { content() }
    } else {
        Box(modifier.padding(vertical = UiSpacing.md)) { content() }
    }
}
