# 协议与架构说明（内部/开发参考）

> 面向用户的使用说明见根目录 `README.md`；发布与版本历史见 `CHANGELOG.md` 与 `docs/INTERNAL_CHANGELOG.md`。

## 模块结构

- **源端**：`SyncEngine` 控制循环（约 20ms）驱动 `SourceSession` 与 `SourcePipeline`；`SystemAudioCapture`（MediaProjection + AudioPlaybackCapture）采集 48kHz/16bit/立体声/20ms 帧；`OpusEncoder` 主编码、`AdpcmAudioCodec` 兜底；`UdpPort` 单发送线程按 `activeTargets` 逐目标单播扇出；`SourceMonitor` + `LocalAudioMute` 负责本机发声接管（静音媒体流、闹钟流延迟播放、音量键/音量广播接管）。
- **接收端**：`UdpPort` 收包 → `ReceiverSession`（握手/时钟同步/STATS/抖动缓冲）→ `ReceiverPlayback`（提前解码、调度、AudioTrack 提交）→ `AudioPlayer`；`DiscoveryManager`/`DiscoveryPort` 负责 57430 端口自动发现。
- **服务与界面**：`SyncService` 前台服务（主线程仅 startForeground/通知/stopSelf；会话启停、MediaProjection、锁操作在单线程 `SyncServiceWorker` 串行）；`SyncViewModel` + Jetpack Compose 界面。
- **线程模型**：会话/播放/编码/发送/收包/发现各自独立线程；共享状态用会话锁或 `@Volatile`；跨进程 AudioManager 调用与回调尽量在锁外执行。

## 协议概要（版本 1）

所有整数小端序。包头固定 32 字节：

| 偏移 | 长度 | 字段 | 说明 |
|---|---|---|---|
| 0 | 4 | magic | 0x4D534E43（"MSNC"） |
| 4 | 1 | version | 1 |
| 5 | 1 | type | 1 AUDIO / 2 HELLO / 3 HELLO_ACK / 4 PING / 5 PONG / 6 STATS / 7 SET_DELAY / 8 BEACON / 9 PROBE |
| 6 | 2 | flags | bit0=1 表示 ADPCM 音频帧 |
| 8 | 8 | sessionId | 源端每次会话随机生成（非 0）；HELLO/PROBE 阶段为 0 |
| 16 | 2 | peerId | 源端固定 0；接收端由源端分配（1..65534）；未分配 0xFFFF |
| 18 | 2 | dstId | 目标 peerId；广播 0xFFFF |
| 20 | 4 | seq | AUDIO 为音频序号（每会话从 0 递增）；控制包为各自计数 |
| 24 | 8 | timestampUs | AUDIO：源端采集时刻（源 MonotonicClock，us）；控制包：发送时刻（us） |

- 负载：HELLO 20B（deviceId[16] + localPort(u16) + preferredDelayMs(u16)）；HELLO_ACK 8B（assignedPeerId(u16) + delayMs(u16) + delayEpoch(u32)）；PONG 30B（echoT1(u64) + t2(u64) + t3(u64) + delayMs(u16) + delayEpoch(u32)）；STATS 16B（maxTransitMs, jitterMs, lateFrames, lossFrames, underruns, bufferedFrames, suggestedDelayMs, reserved 各 u16）；SET_DELAY 6B（delayMs(u16) + delayEpoch(u32)）；BEACON = audioPort(u16) + nameLen(u8) + name(UTF-8 ≤32)；PROBE 空负载。
- 音频：固定 48kHz / 立体声 / 20ms。Opus 256 kbps 为主；ADPCM 384 kbps 兜底（4:1 IMA ADPCM，由 flags bit0=1 判定；每帧 963 字节 = 3 字节状态头（predictor LE16 + index u8）+ 960 字节 nibble，丢帧/重连后可独立重同步）。
- 校验：长度不足/超限（MAX_PACKET_BYTES=1500）、magic/version 不匹配、sessionId/peerId/dstId 不匹配一律丢弃并计数；所有长度字段做上界与溢出检查。接收端按源 IP 过滤（忽略端口，兼容中继/多网卡），严格校验 sessionId / peerId / dstId，并且只对抖动缓冲接受的帧更新活跃时间与统计。源端按槽位源 IP 校验 PING/STATS，活跃槽位不允许其他 IP 以相同 deviceId 的 HELLO 顶替（超时后允许新 IP 重新加入）。
- 连接数量：不设固定上限（`SourceSession` 动态槽位表；peerId 1..65534 动态分配，3.5s 超时回收；协议 peerId 空间耗尽时拒绝新 HELLO）。
- 延迟字段 `delayMs` 为 u16，协议支持 150..3000ms。
- 源端槽位 3.5s 未收到 PING/STATS 判定接收端离线并从扇出移除；接收端 2.5s 无源包进入重连。
- 重连：接收端每 300ms 重发 HELLO；HELLO_ACK 建立新会话（递增 `sessionGeneration`、重置时钟/缓冲/统计）；时钟未就绪时每 50ms 补发 PING，已连接 5s 时钟仍未就绪则自动重连。

## 编码与播放

- **发送端编码**：MediaCodec Opus（256 kbps、VBR、complexity=10）；初始化回退顺序：高质量配置 → 基础配置 → 96 kbps Opus → ADPCM 384 kbps；运行中编码器异常释放重建一次，再失败切 ADPCM。
- **发送队列**：扇出队列容量 32 帧，满丢最旧并计 `droppedFrames`；源端按 `activeTargets` 对每个活跃接收端逐个单播（音频包 dstId 为广播标记，传输层为单播）。
- **接收端时钟同步**：NTP 公式 `offset = ((t2 − t1) + (t3 − t4)) / 2`，仅接受 RTT ≤ 1000ms 样本（常态上限 200ms；启动阶段连续 2 次因 RTT 超限被拒且尚未就绪时放宽到 1000ms 完成粗同步），最近 7 个样本取中位数并一阶平滑，2 个有效样本即可调度，>150ms 异常跳变丢弃；有效样本会打断连续超限计数。
- **抖动缓冲**：默认 220 帧容量（≈4.4s，覆盖 3000ms 最大延迟与抖动余量），按采集时间排序去重，拒绝越界/跳变异常序号（单次跳变 >500 帧拒绝），迟到容差 80ms；启动/重连执行快速对齐，快速对齐与 D 减小丢弃的过期帧只计 `expiredDrops` 不计迟到帧。
- **播放管线**：提前约 30ms 解码 → 低延迟 AudioTrack（USAGE_MEDIA、FLAG_LOW_LATENCY）；≥30ms 偏差时以 ±0.1% 连续相位线性重采样做漂移校正；欠载时略微放慢、播放队列积压时略微加快（双向 ±0.0002）；无帧可播时补 20ms 静音并计欠载；解码输出/播放器队列/就绪队列/抖动缓冲溢出丢弃均计入迟到统计；「已播放帧」按实际提交播放器计数。
- **看门狗**：AudioPlayer / OpusDecoder 异常自动重建（5s 内最多 2 次，超限退避 500ms 并报错）。

## 会话级自适应延迟

范围 150–3000ms，初值 160ms，**会话级统一**（源端决策，本机接管与所有接收端共用同一个 D）。

- 接收端每秒上报 STATS（1 秒窗口增量）：
  - `maxTransitMs`：本窗口 AUDIO 帧 `(到达本地时刻 − (captureTsUs − offset))` 的最大值；
  - `jitterMs`：相对窗口最小值的最大偏离；
  - `lateFrames` / `lossFrames` / `underruns` / `bufferedFrames`；
  - `suggestedDelayMs = clamp(maxTransitMs + 90, 150, 3000)`；若本窗口 `lateFrames > 0` 或 `underruns > 0`，取 `max(suggestedDelayMs, 当前 D + 40)`；否则若 `lossFrames > 0`，取 `max(suggestedDelayMs, 当前 D + 20)`。
- 源端 `AdaptiveDelayController` 聚合所有活跃接收端取最差：
  - **快升**：`needed > 当前 D` 且距上次抬升 ≥1s → `newD = min(3000, min(needed, D + 40))` 立即生效，epoch+1（每秒最多抬一次，从 160ms 升到 3000ms 最多约 71 秒）；
  - **慢降**：所有接收端 `suggested ≤ max(150, 当前 D − 60)` 且迟到/欠载/丢包均为 0 连续达 9 秒 → `newD = max(150, D − 20)`，epoch+1 并重置稳定计时（从 3000ms 回落到 160ms 约需 21 分钟）；
  - 其余情况保持 D 不变。
- D 变化时源端向所有活跃接收端逐个单播 `SET_DELAY(delayMs, delayEpoch)`，同时 HELLO_ACK 与 PONG 都携带当前 D/epoch，丢包也能自动收敛；接收端仅接受 epoch ≥ 本地的更新；D 变化后接收端清空当前 STATS 窗口的事件计数，避免旧窗口事件继续抬高延迟。
- 接收端行为：D 增大时后续帧最多多等 40ms（可能一次短暂间隙，无爆音）；D 减小时丢弃已过期缓冲帧，不补播、不倒灌。

## 本机发声接管

- 会话启动并取得系统音频采集授权后自动启用，无开关。状态：等待媒体声… / 正在接管 / 已接管 / 无法接管或已恢复（ALARM_SILENT、CANNOT_MUTE、CAPTURE_SILENCED、FAILED 等）。
- 检测到媒体声（连续 3 帧 RMS 达阈值）后：初始化延迟播放器（闹钟流）、静音 STREAM_MUSIC、进入验证阶段；验证静音后系统内录仍有声（连续 3 帧非静音）则进入 ACTIVE，否则验证失败。
- 延迟播放时间轴：`captureTs + D − 输出延迟补偿`（与接收端一致）；待播队列 `MAX_PENDING_FRAMES = 200` 帧（覆盖 3000ms 最大延迟 + 1s 余量，避免大延迟时待播帧被挤出导致本机无声）；超过 60ms 迟到容差的帧丢弃。
- 验证失败重武装：最多 3 次，前两次 2s 冷却后回到等待媒体声，第 3 次终态 CAPTURE_SILENCED 并停止接管；失败路径回滚播放器并恢复媒体音量。
- 音量接管：前台拦截音量加/减键转调 STREAM_ALARM；后台监听 `VOLUME_CHANGED_ACTION` 换算媒体档位变化到闹钟档位并重新静音媒体流（含 ROM 静音清零档位保护）；调节音量不退出接管。
- `LocalAudioMute`：静音/恢复/遗留恢复共用进程级锁；先置进程内标记再持久化；恢复并清理持久化后再清标记；恢复失败保留持久化标记供下次启动/界面重建重试；静音失败无法确认时恢复原音量并清理标记。`MiniSyncApp` 启动时兜底恢复上次进程被杀遗留的媒体静音。

## 稳定性与系统集成

- 前台服务（发送端 `mediaProjection` 类型 / 接收端 `mediaPlayback` 类型）、持续通知（仅比较角色/状态文案/消息，变化才更新；提交失败保留旧 key 由 500ms updater 重试）、PARTIAL_WAKE_LOCK + WifiLock(HIGH_PERF) + MulticastLock；发现阶段单独持有 MulticastLock，退后台自动停止发现（主线程不 join，代际号丢弃旧回调）。
- 协议与各缓存队列全有界（丢旧 + 计数）；停止/异常释放全部资源；后台线程异常捕获计数不崩溃。
- 权限弹窗结果回传前 Activity 重建时通过实例状态保存待续启动标记。
- 发布包启用 R8 代码裁剪/混淆与资源收缩（见 `docs/DEVELOPMENT.md`）。

## 端口与网络要求

- 设备需连接同一 Wi-Fi / 热点；关闭路由器 AP 隔离与 VPN。
- 端口：音频/控制 UDP 57421；发现 UDP 57430。防火墙需放行，否则自动发现或连接失败。
- 自动发现依赖 UDP 广播；被阻断时可在发送端查看「本机 IP」，接收端手动输入 `IP`（默认 57421）或 `IP:端口`。
- 明文 UDP，无加密/鉴权，仅限可信局域网使用。

## 真机验收清单

- 发送端 + 1 接收端：接管后两端同时出声，听感无明显回声/错位；音量加/减（前台与后台音乐 App 前台）只改变音量、不退出接管；停止会话恢复媒体音量。
- 1 源 + 2/3 接收端：多端同步，稳态调度偏差 ≤ 20ms（UI 指标）；再逐步增加连接数（如 8–16 台）观察是否出现卡顿、延迟抬升或丢帧。
- 弱网/抖动：人为制造 Wi-Fi 干扰或距离，观察 D 自动抬升与回落，音频不中断或快速恢复；高抖动下确认 D 可超过 500ms 直至 3000ms 上限，且源端本机接管仍正常出声。
- 稳定性：连续播放 30 分钟无崩溃、无持续卡顿；锁屏/切后台正常；接收端断 Wi-Fi 后 3 秒内重连；源端重启后接收端自动恢复；停止/重开多次不泄漏不静音残留。

## 非目标与参考

- 不做蓝牙/BLE、iOS、多发送端、接收端分组、录音/导出、加密与鉴权、旧版 App 协议兼容；不引入 native/JNI 库。
- 设计思路参考 Snapcast（固定延迟 + 源端时间戳 + 客户端时钟同步），未复制其 GPL 源码。
- 使用 AndroidX / Jetpack Compose（Apache-2.0）与 Android 平台能力（MediaCodec、AudioTrack、AudioPlaybackCapture）。
