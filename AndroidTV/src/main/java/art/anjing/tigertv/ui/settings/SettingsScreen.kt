package art.anjing.tigertv.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.DenseListItem
import androidx.tv.material3.ListItemDefaults
import art.anjing.tigertv.ui.player.PlaybackPreferences
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import art.anjing.tigertv.ui.components.ActionButton
import art.anjing.tigertv.ui.components.ScreenTitle
import art.anjing.tigertv.ui.components.UiMetrics
import art.anjing.tigertv.ui.components.TvTextInput
import art.anjing.tigertv.ui.player.DanmakuPreferences
import art.anjing.tigertv.ui.requestFocusSafely
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@Composable
internal fun SettingsScreen() {
    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()
    val preferences = remember(context) { DanmakuPreferences(context) }
    val hasDefault = preferences.hasDefaultServer
    val playback = remember { PlaybackPreferences(context) }
    var autoNext by remember { mutableStateOf(playback.autoNext) }
    var rememberSpeed by remember { mutableStateOf(playback.rememberSpeed) }
    var filterAds by remember { mutableStateOf(playback.filterAds) }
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
    val address = draft.trim().trimEnd('/')
    val valid = address.isEmpty() || address.toHttpUrlOrNull()?.let { it.query == null && it.fragment == null } == true
    LaunchedEffect(hasDefault) { requestFocusSafely(if (hasDefault) playbackFocus else danmakuFocus) }

    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = UiMetrics.pageHorizontalPadding, vertical = UiMetrics.pageVerticalPadding),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            ScreenTitle("设置")
            Column(Modifier.widthIn(max = 840.dp).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("播放", style = MaterialTheme.typography.titleLarge)
                PlaybackSetting("自动连播", autoNext, Modifier.focusRequester(playbackFocus)) { autoNext = it; playback.autoNext = it }
                PlaybackSetting("记忆倍速", rememberSpeed) { rememberSpeed = it; playback.rememberSpeed = it }
                PlaybackSetting("去除广告", filterAds) { filterAds = it; playback.filterAds = it }
                Text("弹幕", style = MaterialTheme.typography.titleLarge)
                Text(if (hasDefault) "自定义服务地址" else "弹幕服务地址", style = MaterialTheme.typography.bodyMedium)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    TvTextInput(draft, { draft = it; savedNotice = "" }, {}, danmakuFocus, Modifier.weight(1f).testTag("danmaku-server"),
                        hint = "https://danmu.example.com", imeAction = ImeAction.Done, focusedScale = 1f)
                    ActionButton(onClick = {
                        keyboard?.hide()
                        preferences.customServer = address
                        saved = address
                        draft = address
                        savedNotice = if (address.isEmpty() && hasDefault) "已恢复默认" else "已保存"
                    }, enabled = valid && address != saved.trimEnd('/'), modifier = Modifier.testTag("danmaku-save")) { Text("保存") }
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
                if (address.isNotEmpty() && !valid) Text("请输入有效的弹幕服务地址", color = MaterialTheme.colorScheme.error)
                else if (savedNotice.isNotEmpty()) {
                    Text(savedNotice, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else if (hasDefault) {
                    Text(
                        if (saved.isNotEmpty()) "当前使用自定义服务" else "当前使用默认服务",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun PlaybackSetting(label: String, enabled: Boolean, modifier: Modifier = Modifier, onChange: (Boolean) -> Unit) {
    DenseListItem(
        selected = enabled,
        modifier = modifier,
        scale = ListItemDefaults.scale(focusedScale = UiMetrics.quarterFocusScale),
        onClick = { onChange(!enabled) },
        headlineContent = { Text(label, style = MaterialTheme.typography.titleMedium) },
        trailingContent = { Text(if (enabled) "开启" else "关闭", style = MaterialTheme.typography.labelLarge) },
    )
}
