/**
 * 主界面（Jetpack Compose）：展示并转发 [SyncViewModel] 暴露的状态与动作。
 * 负责角色切换、语言切换、发送端/接收端控制区、发现列表与手动地址、指标展示及后台保活入口；
 * 自身不持有业务状态，所有会话操作通过回调交给宿主 Activity/ViewModel 处理。
 */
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.audiostream.minisync.BuildConfig
import com.audiostream.minisync.R
import com.audiostream.minisync.core.AppLanguage
import com.audiostream.minisync.core.AudioQuality
import com.audiostream.minisync.core.DiscoveredSource
import com.audiostream.minisync.core.SyncRole
import com.audiostream.minisync.core.SyncStatus
import com.audiostream.minisync.core.TransportMode
import com.audiostream.minisync.core.TransportPolicy
import com.audiostream.minisync.util.TextLocalizer

/**
 * 应用主屏：收集 ViewModel 状态流并纵向排布语言选择、角色卡片、错误提示、当前角色功能区和保活卡片。
 *
 * @param viewModel 界面状态与动作来源
 * @param onStartSource 发送端“开始会话”回调（由 Activity 发起权限检查与媒体投影授权）
 * @param onStartReceiver 接收端“开始会话”回调（由 Activity 完成权限检查后启动接收服务）
 * @param onRequestPermissions 申请录音权限回调
 * @param onOpenBatterySettings 跳转系统电池优化设置回调
 * @param onOpenAppSettings 跳转应用详情设置回调
 * @param onSelectLanguage 切换界面语言回调（Activity 保存后重建界面生效）
 */
@Composable
fun SyncScreen(
    viewModel: SyncViewModel,
    onStartSource: () -> Unit,
    onStartReceiver: () -> Unit,
    onRequestPermissions: () -> Unit,
    onOpenBatterySettings: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onSelectLanguage: (AppLanguage) -> Unit,
) {
    // 订阅 ViewModel 状态流并转为 Compose 状态，任一状态变化触发重组
    val status by viewModel.status.collectAsState()
    val role by viewModel.role.collectAsState()
    val quality by viewModel.quality.collectAsState()
    val transportPolicy by viewModel.transportPolicy.collectAsState()
    val sources by viewModel.sources.collectAsState()
    val selectedSource by viewModel.selectedSource.collectAsState()
    val manualAddress by viewModel.manualAddress.collectAsState()
    val message by viewModel.message.collectAsState()
    val hasRecordAudio by viewModel.hasRecordAudio.collectAsState()
    val language by viewModel.language.collectAsState()

    // 整页可纵向滚动，避免小屏或提示展开时底部内容被裁剪
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(R.string.app_name),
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
            text = stringResource(R.string.subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // 语言选择：跟随系统 / 中文 / English，点击后由 Activity 重建界面生效
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            RoleButton(
                label = stringResource(R.string.language_system),
                selected = language == AppLanguage.SYSTEM,
                enabled = true,
                modifier = Modifier.weight(1f),
                onClick = { onSelectLanguage(AppLanguage.SYSTEM) },
            )
            RoleButton(
                label = stringResource(R.string.language_chinese),
                selected = language == AppLanguage.CHINESE,
                enabled = true,
                modifier = Modifier.weight(1f),
                onClick = { onSelectLanguage(AppLanguage.CHINESE) },
            )
            RoleButton(
                label = stringResource(R.string.language_english),
                selected = language == AppLanguage.ENGLISH,
                enabled = true,
                modifier = Modifier.weight(1f),
                onClick = { onSelectLanguage(AppLanguage.ENGLISH) },
            )
        }

        // 角色选择卡片：会话运行中由内部按钮禁用切换
        RoleCard(role, status.running, viewModel::selectRole)

        // 校验/操作失败提示条（地址非法、权限被拒、运行中切换角色等）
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

        // 按当前角色展示发送端或接收端控制区
        if (role == SyncRole.SOURCE) {
            SourceSection(
                status = status,
                quality = quality,
                transportPolicy = transportPolicy,
                hasRecordAudio = hasRecordAudio,
                onQualitySelected = viewModel::selectQuality,
                onTransportSelected = viewModel::selectTransportPolicy,
                onStart = onStartSource,
                onStop = viewModel::stop,
                onRequestPermissions = onRequestPermissions,
                onOpenAppSettings = onOpenAppSettings,
            )
            // 发送端活跃接收端列表：展示各接收端地址、网络指标与组播状态
            PeerListCard(status.peers)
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

        // 后台保活入口：引导关闭电池优化
        BatteryCard(onOpenBatterySettings)
        Spacer(Modifier.height(8.dp))
        // 网络前提提示：需同一局域网且未开启 AP 隔离/VPN
        Text(
            text = stringResource(R.string.footer_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * 角色选择卡片：并列展示发送端/接收端两个选项并高亮当前角色。
 * 会话运行中禁用切换并提示需先停止会话。
 */
@Composable
private fun RoleCard(role: SyncRole, running: Boolean, onSelect: (SyncRole) -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text(stringResource(R.string.role_title), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                // 发送端：采集本机系统音频分发，并接管本机发声做延迟对齐
                RoleButton(
                    label = stringResource(R.string.role_source),
                    selected = role == SyncRole.SOURCE,
                    enabled = !running,
                    modifier = Modifier.weight(1f),
                    onClick = { onSelect(SyncRole.SOURCE) },
                )
                // 接收端：自动发现或手动连接源端并同步播放
                RoleButton(
                    label = stringResource(R.string.role_receiver),
                    selected = role == SyncRole.RECEIVER,
                    enabled = !running,
                    modifier = Modifier.weight(1f),
                    onClick = { onSelect(SyncRole.RECEIVER) },
                )
            }
            // 运行中禁止切换角色，给出文字提示
            if (running) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = stringResource(R.string.role_running_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

/**
 * 角色按钮：选中态使用实心 Button、未选中使用 OutlinedButton，enabled 控制运行中是否可切换。
 */
@Composable
private fun RoleButton(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    // 选中与未选中分别用实心/描边按钮区分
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

/**
 * 发送端控制区：展示会话状态、本机发声接管状态、延迟、编码与帧计数，
 * 提供会话开始/停止按钮；缺少录音权限时给出重新申请与系统设置入口。
 */
@Composable
private fun SourceSection(
    status: SyncStatus,
    quality: AudioQuality,
    transportPolicy: TransportPolicy,
    hasRecordAudio: Boolean,
    onQualitySelected: (AudioQuality) -> Unit,
    onTransportSelected: (TransportPolicy) -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onRequestPermissions: () -> Unit,
    onOpenAppSettings: () -> Unit,
) {
    val res = LocalContext.current.resources
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text(stringResource(R.string.source_status_title), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(6.dp))
            MetricRow(stringResource(R.string.label_state), TextLocalizer.state(res, status.stateText))
            // 本机发声接管状态（等待/验证/已接管或失败原因，由 SourceMonitor 上报）
            MetricRow(stringResource(R.string.label_takeover), TextLocalizer.takeover(res, status.takeoverStatus).ifBlank { "—" })
            // 发送端关键指标：当前音质、同步延迟、实际编码/帧时长、传输方式与发送/丢帧计数
            MetricRow(stringResource(R.string.label_current_quality), TextLocalizer.quality(res, status.quality))
            MetricRow(stringResource(R.string.label_delay_d), "${status.delayMs} ms")
            MetricRow(stringResource(R.string.label_codec_bitrate), encodeText(status))
            MetricRow(stringResource(R.string.label_transport), sourceTransportText(status, res))
            MetricRow(stringResource(R.string.label_sent_frames), status.sentFrames.toString())
            MetricRow(stringResource(R.string.label_dropped_frames), status.droppedFrames.toString())
            // 有局域网地址时展示本机 IP，便于接收端手动连接
            if (status.localIp.isNotBlank()) MetricRow(stringResource(R.string.label_local_ip), status.localIp)
            // 发送设置：音质档位与传输策略，会话级生效；运行中禁用并给出提示
            Spacer(Modifier.height(8.dp))
            Text(stringResource(R.string.quality_section), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(4.dp))
            // 4 个档位按两行两列排布，窄屏下按钮文字不拥挤
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for (rowItems in AudioQuality.entries.chunked(2)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        for (q in rowItems) {
                            RoleButton(
                                label = "${TextLocalizer.quality(res, q)} ${q.bitrateKbps}k",
                                selected = q == quality,
                                enabled = !status.running,
                                modifier = Modifier.weight(1f),
                                onClick = { onQualitySelected(q) },
                            )
                        }
                        // 末尾不足两项时补空位，保持与上一行等宽对齐
                        if (rowItems.size < 2) Spacer(Modifier.weight(1f))
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(stringResource(R.string.transport_section), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (p in TransportPolicy.entries) {
                    RoleButton(
                        label = TextLocalizer.transportPolicy(res, p),
                        selected = p == transportPolicy,
                        enabled = !status.running,
                        modifier = Modifier.weight(1f),
                        onClick = { onTransportSelected(p) },
                    )
                }
            }
            // 运行中禁止修改发送设置，给出与 ViewModel 一致的提示
            if (status.running) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.running_readonly_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            // 会话附加信息/错误提示（权限、编码回退等）
            if (status.message.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = TextLocalizer.message(res, status.message),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            // 会话主按钮：运行中显示红色“停止会话”，否则显示“开始会话”
            Spacer(Modifier.height(10.dp))
            if (status.running) {
                Button(
                    onClick = onStop,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                    ),
                ) {
                    Text(stringResource(R.string.btn_stop_session))
                }
            } else {
                Button(onClick = onStart, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.btn_start_session))
                }
            }
            // 缺少录音权限时的补救入口：重新申请或跳转应用设置
            if (!hasRecordAudio) {
                Spacer(Modifier.height(6.dp))
                OutlinedButton(onClick = onRequestPermissions, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.btn_request_record))
                }
                Spacer(Modifier.height(6.dp))
                OutlinedButton(onClick = onOpenAppSettings, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.btn_open_app_settings))
                }
            }
            Spacer(Modifier.height(6.dp))
            // 按权限状态说明开始会话前的授权流程
            Text(
                text = stringResource(if (hasRecordAudio) R.string.source_capture_hint_granted else R.string.source_capture_hint_need),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * 接收端控制区：自动发现列表（点击选择源端）、手动输入源地址、会话启停按钮，
 * 以及接收状态与同步指标卡片；会话运行中列表、地址输入与刷新按钮均禁用。
 */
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
    val res = LocalContext.current.resources
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            // 自动发现标题栏：右侧“刷新”按钮仅在未运行时可用
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.discovery_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                )
                TextButton(onClick = onRefresh, enabled = !status.running) {
                    Text(stringResource(R.string.btn_refresh))
                }
            }
            // 未发现源设备时给出排查提示
            if (sources.isEmpty()) {
                Text(
                    text = stringResource(R.string.discovery_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (src in sources) {
                        // 以 host + audioPort + sessionId 三元组判定当前项是否选中
                        val selected = selectedSource?.let {
                            it.host == src.host && it.audioPort == src.audioPort && it.sessionId == src.sessionId
                        } ?: false
                        // 未运行时可点击选择源端；选中项用 primaryContainer 高亮，否则用 surfaceVariant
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
                                Text(
                                    TextLocalizer.sourceName(res, src.name),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                )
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

    // 手动连接卡片：点击发现项会自动填入地址，也可直接输入源端 IP 或 IP:端口
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text(stringResource(R.string.connect_title), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(8.dp))
            // 源地址输入框：运行中锁定，防止会话期间修改连接目标
            OutlinedTextField(
                value = manualAddress,
                onValueChange = onManualAddressChange,
                label = { Text(stringResource(R.string.addr_label)) },
                singleLine = true,
                enabled = !status.running,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.addr_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // 会话主按钮：运行中显示红色“停止会话”，否则按当前地址启动接收端
            Spacer(Modifier.height(10.dp))
            if (status.running) {
                Button(
                    onClick = onStop,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                    ),
                ) {
                    Text(stringResource(R.string.btn_stop_session))
                }
            } else {
                Button(onClick = onStart, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.btn_start_session))
                }
            }
        }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            // 接收端同步指标：延迟/缓冲/端到端/同步误差与帧统计
            Text(stringResource(R.string.receiver_status_title), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(6.dp))
            MetricRow(stringResource(R.string.label_state), TextLocalizer.state(res, status.stateText))
            // 会话附加信息/错误提示
            if (status.message.isNotBlank()) {
                Text(
                    text = TextLocalizer.message(res, status.message),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            // 当前同步延迟与自适应建议延迟（无建议时显示 —）
            MetricRow(stringResource(R.string.label_delay_d), "${status.delayMs} ms")
            MetricRow(stringResource(R.string.label_suggested_delay), if (status.suggestedDelayMs > 0) "${status.suggestedDelayMs} ms" else "—")
            // 往返时延、抖动缓冲深度、端到端延迟与同步误差
            MetricRow(stringResource(R.string.label_rtt), "${status.rttMs} ms")
            MetricRow(stringResource(R.string.label_buffered_frames), status.bufferedFrames.toString())
            MetricRow(stringResource(R.string.label_e2e_latency), "${status.e2eLatencyMs} ms")
            MetricRow(stringResource(R.string.label_sync_error), "${status.syncErrorMs} ms")
            // 帧计数与异常统计：已收/已播、迟到、丢包与欠载
            MetricRow(stringResource(R.string.label_received_frames), status.receivedFrames.toString())
            MetricRow(stringResource(R.string.label_played_frames), status.playedFrames.toString())
            MetricRow(stringResource(R.string.label_late_frames), status.lateFrames.toString())
            MetricRow(stringResource(R.string.label_loss), status.lossFrames.toString())
            MetricRow(stringResource(R.string.label_underruns), status.underruns.toString())
            // 接收到的音质/编码与当前传输方式（仅展示，由源端会话协商决定）
            MetricRow(stringResource(R.string.label_current_quality), TextLocalizer.quality(res, status.quality))
            MetricRow(stringResource(R.string.label_codec_bitrate), encodeText(status))
            MetricRow(
                stringResource(R.string.label_transport),
                TextLocalizer.transportMode(res, status.transportMode),
            )
            // 本机 IP（便于两端核对是否处于同一网段）
            if (status.localIp.isNotBlank()) MetricRow(stringResource(R.string.label_local_ip), status.localIp)
        }
    }
}

/**
 * 发送端接收端列表卡片：展示各活跃接收端的地址、RTT/丢帧/迟到/缓冲与组播状态。
 * 无接收端时给出空状态提示；窄屏下每项分多行展示，避免文字溢出。
 */
@Composable
private fun PeerListCard(peers: List<SyncStatus.PeerStatus>) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text(
                text = stringResource(R.string.peer_list_title, peers.size),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Medium,
            )
            Spacer(Modifier.height(6.dp))
            if (peers.isEmpty()) {
                Text(
                    text = stringResource(R.string.peer_list_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (peer in peers) {
                        // 每个接收端一块独立底色，首行展示编号与地址，其余两行展示指标与组播状态
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(Modifier.padding(8.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = "#${peer.peerId}",
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        text = peer.address.ifBlank { "—" },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = stringResource(
                                        R.string.peer_metrics,
                                        peer.rttMs,
                                        peer.lossFrames,
                                        peer.lateFrames,
                                        peer.bufferedFrames,
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = stringResource(
                                        if (peer.mcastConfirmed) R.string.peer_mcast_confirmed else R.string.peer_mcast_unconfirmed,
                                        peer.multicastRxFrames,
                                    ),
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
}

/** 拼接编码/码率/单帧时长展示文案；编码名为空时用「—」占位。 */
private fun encodeText(status: SyncStatus): String {
    return (status.codecName.ifBlank { "—" }) + " · " + status.bitrateKbps + " kbps · " + status.frameDurationMs + "ms"
}

/** 发送端传输方式展示文案：区分强制单播、组播、自动回退与自动探测中，组播时附带组地址与端口。 */
private fun sourceTransportText(status: SyncStatus, res: android.content.res.Resources): String {
    val mode = when {
        status.transportPolicy == TransportPolicy.UNICAST -> res.getString(R.string.transport_unicast)
        status.transportMode == TransportMode.MULTICAST -> res.getString(R.string.transport_multicast)
        status.transportFallback -> res.getString(R.string.transport_unicast_fallback)
        else -> res.getString(R.string.transport_unicast_probing)
    }
    // 仅在实际使用组播且组地址有效时追加组播端点，便于排查网络问题
    return if (status.transportMode == TransportMode.MULTICAST && status.multicastGroup.isNotBlank()) {
        "$mode ${status.multicastGroup}:${status.multicastPort}"
    } else {
        mode
    }
}

/**
 * 后台保活卡片：说明电池优化对后台采集/播放的影响，并提供跳转系统电池优化设置的按钮。
 */
@Composable
private fun BatteryCard(onOpenBatterySettings: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text(stringResource(R.string.battery_title), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.battery_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            // 由宿主 Activity 打开系统电池优化设置页
            OutlinedButton(onClick = onOpenBatterySettings, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.battery_button))
            }
        }
    }
}

/**
 * 通用指标行：左侧标签占满剩余宽度（浅色），右侧为加粗数值，统一状态卡片的排版。
 */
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
