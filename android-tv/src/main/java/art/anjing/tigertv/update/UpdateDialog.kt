package art.anjing.tigertv.update

import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import art.anjing.tigertv.ui.theme.FloatingPanel
import art.anjing.tigertv.ui.components.ActionButton
import art.anjing.tigertv.ui.components.UiMetrics
import art.anjing.tigertv.ui.components.UiSpacing
import art.anjing.tigertv.ui.requestFocusSafely
import java.io.File
import kotlinx.coroutines.CancellationException

internal enum class UpdateTrigger { Startup, Manual }

@Composable
internal fun UpdateDialog(trigger: UpdateTrigger, onHome: Boolean, close: () -> Unit) {
    var check by remember(trigger) { mutableStateOf<UpdateCheck>(UpdateCheck.Checking) }
    LaunchedEffect(trigger, check) {
        if (check == UpdateCheck.Checking) check = checkForUpdate()
    }
    val update = (check as? UpdateCheck.Available)?.release
    if (trigger == UpdateTrigger.Startup && (!onHome || update == null)) return
    val checking = check == UpdateCheck.Checking
    val failed = check == UpdateCheck.Failed

    val focus = remember { FocusRequester() }
    Dialog(onDismissRequest = close) {
        LaunchedEffect(checking) { requestFocusSafely(focus) }
        FloatingPanel {
            Column(
                Modifier.width(400.dp).padding(UiMetrics.dialogPadding),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(UiSpacing.lg),
            ) {
                Text(when {
                    checking -> "正在检查更新"
                    failed -> "检查更新失败"
                    update == null -> "已是最新版本"
                    else -> "发现新版本 ${update.version}"
                }, style = MaterialTheme.typography.headlineSmall)
                if (update != null) {
                    InstallActions(update, focus, close)
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(UiSpacing.md)) {
                        ActionButton(onClick = close, modifier = Modifier.focusRequester(focus)) {
                            Text(if (checking) "取消" else "关闭")
                        }
                        if (failed) {
                            ActionButton(onClick = { check = UpdateCheck.Checking }) { Text("重试") }
                        }
                    }
                }
            }
        }
    }
}

private sealed class InstallState(val error: String? = null) {
    data object Available : InstallState()
    data class Downloading(val percent: Int) : InstallState()
    data object Verifying : InstallState()
    class Ready(val file: File, error: String? = null) : InstallState(error)
    class Failed(error: String) : InstallState(error)
}

@Composable
private fun InstallActions(update: Release, focus: FocusRequester, close: () -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var state by remember(update) { mutableStateOf<InstallState>(InstallState.Available) }
    val busy = state is InstallState.Downloading || state == InstallState.Verifying
    val apk = (state as? InstallState.Ready)?.file

    fun install(file: File) {
        try {
            if (!context.packageManager.canRequestPackageInstalls()) {
                state = InstallState.Ready(file, "未允许 TigerTV 安装应用")
                return
            }
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", file)
            context.startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
            close()
        } catch (_: RuntimeException) {
            state = InstallState.Ready(file, "无法打开系统安装程序")
        }
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        apk?.let(::install)
    }
    fun requestInstall(file: File) {
        try {
            if (context.packageManager.canRequestPackageInstalls()) {
                install(file)
            } else {
                permission.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${context.packageName}".toUri()))
            }
        } catch (_: RuntimeException) {
            state = InstallState.Ready(file, "无法打开安装权限设置")
        }
    }
    LaunchedEffect(busy) {
        if (!busy) return@LaunchedEffect
        requestFocusSafely(focus)
        try {
            val file = update.download(context) { percent ->
                state = if (percent == 100) InstallState.Verifying else InstallState.Downloading(percent)
            }
            lifecycle.withResumed {
                state = InstallState.Ready(file)
                requestInstall(file)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IllegalArgumentException) {
            state = InstallState.Failed("安装包校验失败")
        } catch (_: Exception) {
            state = InstallState.Failed("下载失败")
        }
    }
    when (val current = state) {
        is InstallState.Downloading -> Text("下载中 ${current.percent}%")
        InstallState.Verifying -> Text("正在校验")
        else -> current.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(UiSpacing.md)) {
        ActionButton(onClick = close, modifier = Modifier.weight(1f).focusRequester(focus)) {
            Text(if (busy) "取消下载" else "稍后")
        }
        if (!busy) {
            ActionButton(modifier = Modifier.weight(1f), primary = true, onClick = {
                if (apk?.isFile == true) requestInstall(apk)
                else state = InstallState.Downloading(0)
            }) {
                Text(if (state == InstallState.Available) "立即更新" else "重试")
            }
        }
    }
}
