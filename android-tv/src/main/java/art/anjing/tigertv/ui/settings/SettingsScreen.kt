package art.anjing.tigertv.ui.settings

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.input.ImeAction
import androidx.tv.material3.Border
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
import art.anjing.tigertv.ui.components.primaryActionBorder
import art.anjing.tigertv.ui.components.primaryActionColors
import art.anjing.tigertv.ui.player.DanmakuPreferences
import art.anjing.tigertv.ui.requestFocusSafely
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun SettingsScreen(focusDanmaku: Boolean = false, viewModel: TigerTVViewModel? = null) {
    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()
    val preferences = remember(context) { DanmakuPreferences.of(context) }
    val hasDefault = preferences.hasDefaultServer
    val playback = remember(context) { PlaybackPreferences.of(context) }
    val playbackSettings by playback.settings.collectAsState()
    var saved by remember { mutableStateOf(preferences.customServer) }
    var draft by remember { mutableStateOf(saved) }
    var savedNotice by remember { mutableStateOf("") }
    LaunchedEffect(savedNotice, saved) {
        if (savedNotice.isNotEmpty()) {
            delay(2500)
            savedNotice = ""
        }
    }
    val playbackFocus = remember { FocusRequester() }
    val danmakuFocus = remember { FocusRequester() }
    val rawAddress = draft.trim().trimEnd('/')
    val normalized = if (rawAddress.isEmpty()) "" else normalizeHttpBaseUrl(rawAddress)
    val valid = normalized != null
    val canSave = normalized != null && normalized != saved.trimEnd('/')
    fun saveServer() {
        val next = normalized ?: return
        if (next == saved.trimEnd('/')) return
        keyboard?.hide()
        preferences.customServer = next
        saved = next
        draft = next
        savedNotice = if (next.isEmpty() && hasDefault) "已恢复默认" else "已保存"
        scope.launch { requestFocusSafely(danmakuFocus) }
    }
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
                Column(verticalArrangement = Arrangement.spacedBy(UiSpacing.compact)) {
                    SectionHeading("弹幕")
                    SettingsField(if (hasDefault) "自定义服务地址" else "弹幕服务地址") {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(UiSpacing.md)) {
                            TvTextInput(draft, { draft = it; savedNotice = "" }, { if (canSave) saveServer() else keyboard?.hide() }, danmakuFocus, Modifier.weight(1f).testTag("danmaku-server"),
                                hint = "https://danmu-api.example.com", imeAction = ImeAction.Done, isError = rawAddress.isNotEmpty() && !valid)
                            ActionButton(onClick = ::saveServer, enabled = canSave,
                                colors = primaryActionColors(), border = primaryActionBorder(),
                                modifier = Modifier.testTag("danmaku-save")) { Text("保存") }
                            if (hasDefault && saved.isNotEmpty()) {
                                ActionButton(onClick = {
                                    keyboard?.hide()
                                    preferences.customServer = ""
                                    saved = ""
                                    draft = ""
                                    savedNotice = "已恢复默认"
                                    scope.launch { requestFocusSafely(danmakuFocus) }
                                }, modifier = Modifier.testTag("danmaku-reset")) { Text("恢复默认") }
                            }
                        }
                    }
                    if (rawAddress.isNotEmpty() && !valid) Text("请输入有效的弹幕服务地址", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                    else if (savedNotice.isNotEmpty()) {
                        Text(savedNotice, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (viewModel != null) LibrarySettings(viewModel)
            }
        }
    }
}

@Composable
private fun SettingsField(label: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(UiSpacing.xs)) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        content()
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
        colors = ListItemDefaults.colors(
            containerColor = Color.Transparent,
            contentColor = colors.onSurface,
            focusedContainerColor = colors.surfaceVariant,
            focusedContentColor = colors.onSurface,
        ),
        border = ListItemDefaults.border(focusedBorder = Border(BorderStroke(UiMetrics.focusBorderWidth, colors.onSurface))),
        scale = ListItemDefaults.scale(focusedScale = 1f),
        onClick = { onChange(!enabled) },
        headlineContent = { Text(label, style = MaterialTheme.typography.titleMedium) },
        trailingContent = { Switch(checked = enabled, onCheckedChange = null) },
    )
}

@Composable
private fun LibrarySettings(viewModel: TigerTVViewModel) {
    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    val current = viewModel.libraryConfig
    var server by remember { mutableStateOf(current?.server.orEmpty()) }
    val focus = remember { FocusRequester() }
    val valid = server.isBlank() || normalizeHttpBaseUrl(server) != null
    val unchanged = server.trim().trimEnd('/') == current?.server.orEmpty()
    val canSave = valid && !viewModel.isRefreshingLibrary && (!unchanged || viewModel.libraryFailed)
    fun saveLibrary() {
        if (!canSave) return
        keyboard?.hide()
        val config = LibraryPreferences.save(context, server)
        server = config?.server.orEmpty()
        viewModel.configureLibrary(config)
    }
    Column(verticalArrangement = Arrangement.spacedBy(UiSpacing.compact)) {
        SectionHeading("TigerShelf")
        SettingsField("服务地址") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(UiSpacing.md)) {
                TvTextInput(server, { server = it }, ::saveLibrary, focus, Modifier.weight(1f),
                    hint = "http://192.168.1.10:4390", imeAction = ImeAction.Done, isError = !valid)
                ActionButton(enabled = canSave, onClick = ::saveLibrary,
                    colors = primaryActionColors(), border = primaryActionBorder()) {
                    Text(if (unchanged && viewModel.libraryFailed) "重试" else "保存")
                }
            }
        }
        if (!valid) {
            Text("请输入有效的 TigerShelf 服务地址", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        } else if (unchanged && viewModel.libraryStatus.isNotEmpty()) {
            Text(viewModel.libraryStatus, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
