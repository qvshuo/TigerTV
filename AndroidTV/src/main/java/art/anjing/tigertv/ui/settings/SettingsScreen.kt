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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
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
import art.anjing.tigertv.ui.components.SectionHeading
import art.anjing.tigertv.ui.components.UiSpacing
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
    val address = draft.trim().trimEnd('/')
    val valid = address.isEmpty() || address.toHttpUrlOrNull()?.let {
        it.username.isEmpty() && it.password.isEmpty() && it.query == null && it.fragment == null
    } == true
    val canSave = valid && address != saved.trimEnd('/')
    fun saveServer() {
        if (!canSave) return
        keyboard?.hide()
        preferences.customServer = address
        saved = address
        draft = address
        savedNotice = if (address.isEmpty() && hasDefault) "已恢复默认" else "已保存"
    }
    LaunchedEffect(Unit) { requestFocusSafely(if (hasDefault) playbackFocus else danmakuFocus) }

    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = UiMetrics.pageHorizontalPadding, vertical = UiMetrics.pageVerticalPadding),
            verticalArrangement = Arrangement.spacedBy(UiSpacing.md)) {
            ScreenTitle("设置")
            Column(Modifier.widthIn(max = 840.dp).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(UiSpacing.choiceColumn)) {
                SectionHeading("播放")
                PlaybackSetting("自动连播", playbackSettings.autoNext, Modifier.focusRequester(playbackFocus)) { playback.autoNext = it }
                PlaybackSetting("记忆倍速", playbackSettings.rememberSpeed) { playback.rememberSpeed = it }
                PlaybackSetting("去除广告", playbackSettings.filterAds) { playback.filterAds = it }
                SectionHeading("弹幕")
                Text(if (hasDefault) "自定义服务地址" else "弹幕服务地址", style = MaterialTheme.typography.bodyMedium)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(UiSpacing.md)) {
                    TvTextInput(draft, { draft = it; savedNotice = "" }, { keyboard?.hide() }, danmakuFocus, Modifier.weight(1f).testTag("danmaku-server"),
                        hint = "https://danmu.example.com", imeAction = ImeAction.Done, focusedScale = 1f)
                    ActionButton(onClick = ::saveServer, enabled = canSave, modifier = Modifier.testTag("danmaku-save")) { Text("保存") }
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
        modifier = modifier.semantics {
            role = Role.Switch
            toggleableState = ToggleableState(enabled)
        },
        scale = ListItemDefaults.scale(focusedScale = UiMetrics.quarterFocusScale),
        onClick = { onChange(!enabled) },
        headlineContent = { Text(label, style = MaterialTheme.typography.titleMedium) },
        trailingContent = { Text(if (enabled) "开启" else "关闭", style = MaterialTheme.typography.labelLarge) },
    )
}
