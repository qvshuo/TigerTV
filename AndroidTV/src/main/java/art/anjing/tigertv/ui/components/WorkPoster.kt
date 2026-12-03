package art.anjing.tigertv.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest

@Composable
internal fun WorkPoster(
    workId: String,
    urls: List<String>,
    title: String,
    modifier: Modifier = Modifier,
    shape: Shape = MaterialTheme.shapes.small,
    headers: Map<String, String> = emptyMap(),
    onShown: (String) -> Unit = {},
) {
    Box(
        modifier = modifier.clip(shape).background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center
    ) {
        val context = LocalContext.current.applicationContext
        var loadedUrl by rememberSaveable(workId) { mutableStateOf<String?>(null) }
        var failedUrls by remember(workId) { mutableStateOf(emptySet<String>()) }
        val url = loadedUrl ?: urls.firstOrNull { it !in failedUrls }
        var imageReady by remember(url) { mutableStateOf(false) }
        val request = remember(url, headers, context) {
            url?.let {
                ImageRequest.Builder(context).data(it).size(320, 480).apply {
                    if (headers.isNotEmpty()) {
                        httpHeaders(NetworkHeaders.Builder().apply {
                            headers.forEach { (k, v) -> set(k, v) }
                        }.build())
                    }
                }.build()
            }
        }
        if (!imageReady) CoverPlaceholder(title)
        if (request != null && url != null) {
            AsyncImage(
                model = request,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
                onSuccess = { imageReady = true; loadedUrl = url; onShown(url) },
                onError = {
                    imageReady = false
                    failedUrls = failedUrls + url
                    if (loadedUrl == url) loadedUrl = null
                }
            )
        }
    }
}

@Composable
private fun CoverPlaceholder(title: String) {
    Box(
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = title.take(1).ifEmpty { "?" },
            style = MaterialTheme.typography.displayMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
        )
    }
}
