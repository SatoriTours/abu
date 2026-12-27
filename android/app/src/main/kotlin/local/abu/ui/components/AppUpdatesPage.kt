package local.abu.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import local.abu.update.UpdateChannel
import local.abu.update.UpdateController
import local.abu.update.UpdatePhase
import local.abu.update.UpdateState

internal fun updateStatus(phase: UpdatePhase): String = when (phase) {
    UpdatePhase.Idle -> "可以检查所选渠道的更新。"
    UpdatePhase.Checking -> "正在检查更新…"
    UpdatePhase.UpToDate -> "已是所选渠道的最新版本。"
    UpdatePhase.NotPublished -> "该渠道还没有发布版本。"
    is UpdatePhase.WaitingForStable -> "当前测试版更新，等待更高版本的正式版。"
    is UpdatePhase.Available -> "可更新至 ${phase.release.versionName}。"
    is UpdatePhase.Downloading -> "正在下载 ${phase.progress}%"
    is UpdatePhase.ReadyToInstall -> "${phase.release.versionName} 已下载。请在系统安装器中确认。"
    is UpdatePhase.AwaitingInstallPermission -> "请在系统设置中允许此应用安装更新，返回后再点安装。"
    is UpdatePhase.Failed -> "${phase.failure.display}。 ${phase.detail}"
}

@Composable
internal fun AppUpdatesPage(controller: UpdateController, state: UpdateState, onBack: () -> Unit) {
    Column(Modifier.fillMaxSize().wrapContentWidth().widthIn(max = 680.dp).verticalScroll(rememberScrollState())) {
        SettingsPageHeader("应用更新", onBack = onBack)
        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("当前版本 ${state.installedVersionName}（${state.installedVersionCode}）")
            Text("安装来源 ${state.installedChannelLabel}")
            Text("更新渠道", style = MaterialTheme.typography.titleMedium)
            Column(Modifier.selectableGroup()) {
                UpdateChannel.entries.forEach { channel ->
                    val selected = state.selectedChannel == channel
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .selectable(selected, role = Role.RadioButton) { controller.selectChannel(channel) },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected, onClick = null, modifier = Modifier.padding(horizontal = 12.dp))
                        Text(channel.label)
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("前台自动检查", Modifier.weight(1f))
                Switch(state.autoCheckEnabled, controller::setAutoCheck)
            }
            val phase = state.phase
            Text(
                updateStatus(phase),
                Modifier.semantics { if (phase !is UpdatePhase.Downloading) liveRegion = LiveRegionMode.Polite },
                color = if (phase is UpdatePhase.Failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            )
            when (phase) {
                UpdatePhase.Checking -> OutlinedButton(controller::cancelCheck) { Text("取消检查") }
                is UpdatePhase.Downloading -> {
                    LinearProgressIndicator(progress = { phase.progress / 100f }, modifier = Modifier.fillMaxWidth())
                    OutlinedButton(controller::cancelDownload) { Text("取消下载") }
                }
                is UpdatePhase.Available -> Button(controller::download) { Text("下载更新") }
                is UpdatePhase.ReadyToInstall, is UpdatePhase.AwaitingInstallPermission -> {
                    Button(controller::install) { Text("安装更新") }
                    OutlinedButton(controller::dismiss) { Text("暂不安装") }
                }
                else -> Unit
            }
            if (phase !is UpdatePhase.Checking && phase !is UpdatePhase.Downloading) {
                OutlinedButton(controller::checkNow) { Text("检查更新") }
            }
        }
    }
}

@Composable
internal fun AppUpdateNotice(versionName: String, onDismiss: () -> Unit, onOpen: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.secondaryContainer) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("有应用更新 · $versionName", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
            TextButton(onOpen) { Text("查看") }
            TextButton(onDismiss) { Text("关闭") }
        }
    }
}
