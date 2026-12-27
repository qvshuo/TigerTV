package art.anjing.tigertv.ui.settings

import art.anjing.tigertv.ui.components.focusRing
import art.anjing.tigertv.BuildConfig
import androidx.compose.foundation.layout.*
import art.anjing.tigertv.ui.viewmodel.TigerTVViewModel
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.input.ImeAction
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.DenseListItem
import androidx.tv.material3.ListItemDefaults
import androidx.tv.material3.Switch
import art.anjing.tigertv.ui.player.PlaybackPreferences
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import art.anjing.tigertv.ui.components.ActionButton
import art.anjing.tigertv.ui.components.ScreenTitle
import art.anjing.tigertv.ui.components.SectionHeading
import art.anjing.tigertv.ui.components.UiSpacing
import art.anjing.tigertv.ui.components.UiMetrics
import art.anjing.tigertv.ui.components.TvTextInput
import art.anjing.tigertv.ui.player.DanmakuPreferences
import art.anjing.tigertv.ui.requestFocusSafely
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun SettingsScreen(
    focusDanmaku: Boolean = false,
    viewModel: TigerTVViewModel? = null,
    onCheckUpdate: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val preferences = remember(context) { DanmakuPreferences.of(context) }
    val hasDefault = preferences.hasDefaultServer
    val playback = remember(context) { PlaybackPreferences.of(context) }
    val playbackSettings by playback.settings.collectAsState()
    var saved by remember { mutableStateOf(preferences.customServer) }
    val playbackFocus = remember { FocusRequester() }
    val danmakuFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { requestFocusSafely(if (focusDanmaku) danmakuFocus else playbackFocus) }

    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = UiMetrics.pageHorizontalPadding, vertical = UiMetrics.pageVerticalPadding),
            verticalArrangement = Arrangement.spacedBy(UiSpacing.md)) {
            ScreenTitle("设置")
            Column(Modifier.widthIn(max = UiMetrics.settingsMaxWidth).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(UiSpacing.lg)) {
                Column(verticalArrangement = Arrangement.spacedBy(UiSpacing.compact)) {
                    SectionHeading("播放")
                    PlaybackSetting("自动连播", playbackSettings.autoNext, Modifier.focusRequester(playbackFocus)) { playback.autoNext = it }
                    PlaybackSetting("记忆倍速", playbackSettings.rememberSpeed) { playback.rememberSpeed = it }
                }
                ServerField(
                    title = "弹幕", label = if (hasDefault) "自定义服务地址" else "弹幕服务地址",
                    saved = saved, focus = danmakuFocus, hint = "https://danmu-api.example.com",
                    tag = "danmaku", hasDefault = hasDefault,
                ) {
                    preferences.customServer = it
                    saved = it
                }
                if (viewModel != null) {
                    ServerField(
                        title = "TigerShelf", label = "服务地址", saved = viewModel.libraryConfig?.server.orEmpty(),
                        focus = remember { FocusRequester() }, hint = "http://192.168.1.10:4390", tag = "shelf",
                        loading = viewModel.isRefreshingLibrary, failed = viewModel.libraryFailed,
                    ) { viewModel.configureLibrary(LibraryPreferences.save(context, it)) }
                }
                if (onCheckUpdate != null) {
                    Column(verticalArrangement = Arrangement.spacedBy(UiSpacing.compact)) {
                        SectionHeading("版本")
                        Text("TigerTV ${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        ActionButton(onClick = onCheckUpdate) { Text("检查更新") }
                    }
                }
            }
        }
    }
}

@Composable
private fun PlaybackSetting(label: String, enabled: Boolean, modifier: Modifier = Modifier, onChange: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    DenseListItem(
        selected = false,
        modifier = modifier.semantics {
            role = Role.Switch
            toggleableState = ToggleableState(enabled)
        },
        shape = ListItemDefaults.shape(MaterialTheme.shapes.large),
        colors = ListItemDefaults.colors(
            containerColor = Color.Transparent,
            contentColor = colors.onSurface,
            focusedContainerColor = colors.surfaceVariant,
            focusedContentColor = colors.onSurface,
        ),
        border = ListItemDefaults.border(focusedBorder = focusRing()),
        scale = ListItemDefaults.scale(focusedScale = 1f),
        onClick = { onChange(!enabled) },
        headlineContent = { Text(label, style = MaterialTheme.typography.titleMedium) },
        trailingContent = { Switch(checked = enabled, onCheckedChange = null) },
    )
}

@Composable
private fun ServerField(
    title: String, label: String, saved: String, focus: FocusRequester, hint: String, tag: String,
    hasDefault: Boolean = false, loading: Boolean = false, failed: Boolean = false, save: (String) -> Unit,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()
    var draft by remember(saved) { mutableStateOf(saved) }
    var notice by remember { mutableStateOf("") }
    val address = if (draft.isBlank()) "" else normalizeHttpBaseUrl(draft)
    val unchanged = address == saved.trimEnd('/')
    val canSave = !loading && address != null && (!unchanged || failed)
    fun submit(value: String) {
        keyboard?.hide()
        save(value)
        draft = value
        notice = if (value.isEmpty() && hasDefault) "已恢复默认" else "已保存"
        scope.launch { requestFocusSafely(focus) }
    }
    LaunchedEffect(notice, loading, saved) {
        if (notice.isNotEmpty() && !loading) {
            delay(2500)
            notice = ""
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(UiSpacing.compact)) {
        SectionHeading(title)
        Column(verticalArrangement = Arrangement.spacedBy(UiSpacing.xs)) {
            Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(UiSpacing.md)) {
                TvTextInput(draft, { draft = it; notice = "" },
                    { if (canSave) submit(address) else keyboard?.hide() }, focus,
                    Modifier.weight(1f).testTag("$tag-server"), hint = hint, imeAction = ImeAction.Done, isError = address == null)
                ActionButton(enabled = canSave, onClick = { address?.let(::submit) },
                    modifier = Modifier.testTag("$tag-save"), primary = true) {
                    Text(when {
                        loading -> "连接中"
                        unchanged && failed -> "重试"
                        else -> "保存"
                    })
                }
                if (hasDefault && saved.isNotEmpty()) {
                    ActionButton(onClick = { submit("") }, modifier = Modifier.testTag("$tag-reset")) { Text("恢复默认") }
                }
            }
        }
        val error = when {
            address == null -> "请输入有效的${title}服务地址"
            failed && unchanged -> "无法连接 $title"
            else -> null
        }
        val message = error ?: notice.takeIf { !loading && it.isNotEmpty() }
        if (message != null) {
            Text(message, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyMedium,
                color = if (error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
