package com.audiostream.minisync.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.audiostream.minisync.BuildConfig
import com.audiostream.minisync.core.DiscoveredSource
import com.audiostream.minisync.core.SyncRole
import com.audiostream.minisync.core.SyncStatus

@Composable
fun SyncScreen(
    viewModel: SyncViewModel,
    onStartSource: () -> Unit,
    onStartReceiver: () -> Unit,
    onRequestPermissions: () -> Unit,
    onOpenBatterySettings: () -> Unit,
    onOpenAppSettings: () -> Unit,
) {
    val status by viewModel.status.collectAsState()
    val role by viewModel.role.collectAsState()
    val sources by viewModel.sources.collectAsState()
    val selectedSource by viewModel.selectedSource.collectAsState()
    val manualAddress by viewModel.manualAddress.collectAsState()
    val message by viewModel.message.collectAsState()
    val hasRecordAudio by viewModel.hasRecordAudio.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "音频同步",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = "v${BuildConfig.VERSION_NAME}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            text = "局域网 Wi-Fi 音频同步 · 1 源 + 多接收端",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        RoleCard(role, status.running, viewModel::selectRole)

        if (message.isNotBlank()) {
            Surface(
                color = MaterialTheme.colorScheme.errorContainer,
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = message,
                    modifier = Modifier.padding(12.dp),
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }

        if (role == SyncRole.SOURCE) {
            SourceSection(
                status = status,
                hasRecordAudio = hasRecordAudio,
                onStart = onStartSource,
                onStop = viewModel::stop,
                onRequestPermissions = onRequestPermissions,
                onOpenAppSettings = onOpenAppSettings,
            )
        } else {
            ReceiverSection(
                status = status,
                sources = sources,
                selectedSource = selectedSource,
                manualAddress = manualAddress,
                onSelectSource = viewModel::selectSource,
                onManualAddressChange = viewModel::onManualAddressChange,
                onRefresh = viewModel::refreshDiscovery,
                onStart = onStartReceiver,
                onStop = viewModel::stop,
            )
        }

        BatteryCard(onOpenBatterySettings)
        Spacer(Modifier.height(8.dp))
        Text(
            text = "两台设备需在同一 Wi-Fi/热点，关闭 AP 隔离或 VPN。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun RoleCard(role: SyncRole, running: Boolean, onSelect: (SyncRole) -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text("角色", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                RoleButton(
                    label = "发送端：本机采集并接管发声",
                    selected = role == SyncRole.SOURCE,
                    enabled = !running,
                    modifier = Modifier.weight(1f),
                    onClick = { onSelect(SyncRole.SOURCE) },
                )
                RoleButton(
                    label = "接收端：接收并同步播放",
                    selected = role == SyncRole.RECEIVER,
                    enabled = !running,
                    modifier = Modifier.weight(1f),
                    onClick = { onSelect(SyncRole.RECEIVER) },
                )
            }
            if (running) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "会话运行中不可切换角色，请先停止会话。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun RoleButton(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    if (selected) {
        Button(onClick = onClick, enabled = enabled, modifier = modifier) {
            Text(label, style = MaterialTheme.typography.bodySmall, maxLines = 2)
        }
    } else {
        OutlinedButton(onClick = onClick, enabled = enabled, modifier = modifier) {
            Text(label, style = MaterialTheme.typography.bodySmall, maxLines = 2)
        }
    }
}

@Composable
private fun SourceSection(
    status: SyncStatus,
    hasRecordAudio: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onRequestPermissions: () -> Unit,
    onOpenAppSettings: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text("发送端状态", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(6.dp))
            MetricRow("状态", status.stateText)
            MetricRow("本机发声接管", status.takeoverStatus.ifBlank { "—" })
            MetricRow("当前延迟 D", "${status.delayMs} ms")
            MetricRow(
                "编码",
                if (status.codecName.isBlank()) "—" else "${status.codecName} ${status.bitrateKbps} kbps",
            )
            MetricRow("已发送帧", status.sentFrames.toString())
            MetricRow("丢帧", status.droppedFrames.toString())
            if (status.localIp.isNotBlank()) MetricRow("本机 IP", status.localIp)
            if (status.message.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = status.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Spacer(Modifier.height(10.dp))
            if (status.running) {
                Button(
                    onClick = onStop,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                    ),
                ) {
                    Text("停止会话")
                }
            } else {
                Button(onClick = onStart, modifier = Modifier.fillMaxWidth()) {
                    Text("开始会话")
                }
            }
            if (!hasRecordAudio) {
                Spacer(Modifier.height(6.dp))
                OutlinedButton(onClick = onRequestPermissions, modifier = Modifier.fillMaxWidth()) {
                    Text("申请录音权限")
                }
                Spacer(Modifier.height(6.dp))
                OutlinedButton(onClick = onOpenAppSettings, modifier = Modifier.fillMaxWidth()) {
                    Text("打开系统设置授权")
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = if (hasRecordAudio) {
                    "开始会话会请求系统音频捕获授权（媒体投影），用于采集本机正在播放的声音。"
                } else {
                    "需要录音权限用于系统音频采集；点击开始会话会先申请权限。"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ReceiverSection(
    status: SyncStatus,
    sources: List<DiscoveredSource>,
    selectedSource: DiscoveredSource?,
    manualAddress: String,
    onSelectSource: (DiscoveredSource) -> Unit,
    onManualAddressChange: (String) -> Unit,
    onRefresh: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "自动发现",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                )
                TextButton(onClick = onRefresh, enabled = !status.running) {
                    Text("刷新")
                }
            }
            if (sources.isEmpty()) {
                Text(
                    text = "未发现源设备。请确认源端已开始会话、两台设备在同一 Wi-Fi，或手动输入地址。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (src in sources) {
                        val selected = selectedSource?.let {
                            it.host == src.host && it.audioPort == src.audioPort && it.sessionId == src.sessionId
                        } ?: false
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = if (selected) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = !status.running) { onSelectSource(src) },
                        ) {
                            Column(Modifier.padding(8.dp)) {
                                Text(src.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                Text(
                                    text = src.endpoint,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text("连接源端", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = manualAddress,
                onValueChange = onManualAddressChange,
                label = { Text("源地址（IP 或 IP:端口，默认 57421）") },
                singleLine = true,
                enabled = !status.running,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "也可点击上方发现的设备自动填入；示例：192.168.1.10 或 10.0.2.2:57450",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(10.dp))
            if (status.running) {
                Button(
                    onClick = onStop,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                    ),
                ) {
                    Text("停止会话")
                }
            } else {
                Button(onClick = onStart, modifier = Modifier.fillMaxWidth()) {
                    Text("开始会话")
                }
            }
        }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text("接收状态与指标", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(6.dp))
            MetricRow("状态", status.stateText)
            if (status.message.isNotBlank()) {
                Text(
                    text = status.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            MetricRow("当前延迟 D", "${status.delayMs} ms")
            MetricRow("建议延迟", if (status.suggestedDelayMs > 0) "${status.suggestedDelayMs} ms" else "—")
            MetricRow("RTT", "${status.rttMs} ms")
            MetricRow("缓冲帧数", status.bufferedFrames.toString())
            MetricRow("端到端延迟", "${status.e2eLatencyMs} ms")
            MetricRow("同步误差", "${status.syncErrorMs} ms")
            MetricRow("已接收帧", status.receivedFrames.toString())
            MetricRow("已播放帧", status.playedFrames.toString())
            MetricRow("迟到帧", status.lateFrames.toString())
            MetricRow("丢包", status.lossFrames.toString())
            MetricRow("欠载", status.underruns.toString())
            MetricRow(
                "编码",
                if (status.codecName.isBlank()) "—" else "${status.codecName} ${status.bitrateKbps} kbps",
            )
            if (status.localIp.isNotBlank()) MetricRow("本机 IP", status.localIp)
        }
    }
}

@Composable
private fun BatteryCard(onOpenBatterySettings: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text("后台保活", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(4.dp))
            Text(
                text = "关闭电池优化可降低锁屏/后台时被系统限制采集或播放的概率。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            OutlinedButton(onClick = onOpenBatterySettings, modifier = Modifier.fillMaxWidth()) {
                Text("关闭电池优化（推荐）")
            }
        }
    }
}

@Composable
private fun MetricRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
        )
    }
}
